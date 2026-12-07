package com.winlator.xserver.extensions;

import static com.winlator.xserver.XClientRequestHandler.RESPONSE_CODE_SUCCESS;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.util.SparseArray;
import android.view.Choreographer;

import com.winlator.renderer.ASurfaceRenderer;
import com.winlator.renderer.GPUImage;
import com.winlator.renderer.Texture;
import com.winlator.renderer.VulkanRenderer;
import com.winlator.renderer.XServerRenderer;
import com.winlator.xconnector.XInputStream;
import com.winlator.xconnector.XOutputStream;
import com.winlator.xconnector.XStreamLock;
import com.winlator.xenvironment.components.VortekRendererComponent;
import com.winlator.xserver.Bitmask;
import com.winlator.xserver.Drawable;
import com.winlator.xserver.Pixmap;
import com.winlator.xserver.Window;
import com.winlator.xserver.XClient;
import com.winlator.xserver.XLock;
import com.winlator.xserver.XServer;
import com.winlator.xserver.errors.BadImplementation;
import com.winlator.xserver.errors.BadMatch;
import com.winlator.xserver.errors.BadPixmap;
import com.winlator.xserver.errors.BadWindow;
import com.winlator.xserver.errors.XRequestError;
import com.winlator.xserver.events.PresentCompleteNotify;
import com.winlator.xserver.events.PresentIdleNotify;

import java.io.IOException;
import java.util.List;

public class PresentExtension implements Extension {
    public static final byte MAJOR_OPCODE = -103;
    public enum Kind { PIXMAP, MSC_NOTIFY }
    public enum Mode { COPY, FLIP, SKIP }

    private final SparseArray<Event> events = new SparseArray<>();
    // Read by the pacer thread when it releases a pixmap's idle fence.
    private volatile SyncExtension syncExtension;
    private byte firstEventId = 0;
    private byte firstErrorId = 0;

    // Target FPS for the back-pressure limiter. 0 disables limiting (notifies fire
    // immediately). Set from XServerScreen when the user toggles the FPS cap.
    private volatile int frameRateLimit = 0;

    // Refresh rate of the display the game is shown on: the vsync grid the pacer locks to.
    private volatile float displayRefreshRate = 60f;

    // Mailbox semantics for the pacing scheduler: when a new present supersedes a
    // still-pending pixmap on the same window, release the superseded one
    // immediately instead of holding it to the schedule. Armed only while
    // bionic-fg is active — the layer owns base pacing then, and it presents at
    // multiplier x the cap, so releases must track presents or its generated
    // frames starve the swapchain.
    private volatile boolean eagerIdleRelease = false;

    public void setEagerIdleRelease(boolean eager) {
        this.eagerIdleRelease = eager;
    }

    private static class PendingIdle {
        final Window window; final Pixmap pixmap; final int serial; final int idleFence;
        PendingIdle(Window w, Pixmap p, int s, int f) {
            window = w; pixmap = p; serial = s; idleFence = f;
        }
    }

    // Held pixmaps go back to the game on display vsyncs, from a thread of their own:
    // the X connector threads have no looper, so they can't get a Choreographer, which
    // used to leave a busy-waiting pacer thread running for the rest of the process.
    // pacer, pacerChoreographer and vsyncCallbackPosted are only touched on that thread.
    private final PresentPacer<PendingIdle> pacer = new PresentPacer<>();
    private HandlerThread pacerThread;
    private Handler pacerHandler;
    private boolean pacerUnavailable = false;
    private Choreographer pacerChoreographer;
    private boolean vsyncCallbackPosted = false;
    private final Choreographer.FrameCallback vsyncCallback = this::onVsync;

    public void setFrameRateLimit(int limit) {
        this.frameRateLimit = Math.max(0, limit);
        if (frameRateLimit == 0) {
            Handler handler = existingPacerHandler();
            if (handler != null) handler.post(() -> releaseAll(pacer.drainAll()));
        }
    }

    /** The refresh rate of the game's display, so pixmaps are released on its vsync grid. */
    public void setDisplayRefreshRate(float hz) {
        if (hz > 1f) displayRefreshRate = hz;
    }

    public void close() {
        HandlerThread thread;
        Handler handler;
        synchronized (this) {
            thread = pacerThread;
            handler = pacerHandler;
            pacerThread = null;
            pacerHandler = null;
        }
        if (thread == null) return;
        // Hand back what is still held, then let the thread end.
        handler.post(() -> releaseAll(pacer.drainAll()));
        thread.quitSafely();
    }

    private synchronized Handler existingPacerHandler() {
        return pacerHandler;
    }

    // Null if the thread couldn't start: the caller then releases at once rather than not at all.
    private synchronized Handler pacerHandler() {
        if (pacerHandler == null && !pacerUnavailable) {
            HandlerThread thread = new HandlerThread("PresentPacer", Process.THREAD_PRIORITY_DISPLAY);
            thread.start();
            Looper looper = thread.getLooper();
            if (looper == null) {
                pacerUnavailable = true;
                return null;
            }
            pacerThread = thread;
            pacerHandler = new Handler(looper);
        }
        return pacerHandler;
    }

    // Pacer thread.
    private void postVsyncCallback() {
        if (vsyncCallbackPosted) return;
        if (pacerChoreographer == null) pacerChoreographer = Choreographer.getInstance();
        vsyncCallbackPosted = true;
        pacerChoreographer.postFrameCallback(vsyncCallback);
    }

    // Pacer thread, once per display vsync while pixmaps are held.
    private void onVsync(long frameTimeNanos) {
        vsyncCallbackPosted = false;
        long vsyncPeriodNs = (long) (1_000_000_000.0 / displayRefreshRate);
        releaseAll(pacer.onVsync(frameTimeNanos, frameRateLimit, vsyncPeriodNs));
        if (pacer.hasPending()) postVsyncCallback();
    }

    private void releaseAll(List<PendingIdle> idles) {
        for (PendingIdle idle : idles) {
            sendIdleNotify(idle.window, idle.pixmap, idle.serial, idle.idleFence);
        }
    }

    // The renderer parameter is unused since pacing moved to its own thread; kept so the call sites stay as they are.
    private void scheduleIdleNotify(Window window, Pixmap pixmap, int serial,
                                    int idleFence, int targetFps, VulkanRenderer renderer) {
        if (targetFps <= 0) {
            sendIdleNotify(window, pixmap, serial, idleFence);
            return;
        }

        final PendingIdle idle = new PendingIdle(window, pixmap, serial, idleFence);
        final boolean eager = eagerIdleRelease;
        Handler handler = pacerHandler();
        boolean queued = handler != null && handler.post(() -> {
            if (eager) releaseAll(pacer.releaseWindow(window.id));
            pacer.enqueue(window.id, idle);
            postVsyncCallback();
        });
        if (!queued) sendIdleNotify(window, pixmap, serial, idleFence);
    }

    private static abstract class ClientOpcodes {
        static final byte QUERY_VERSION = 0;
        static final byte PRESENT_PIXMAP = 1;
        static final byte SELECT_INPUT = 3;
    }

    private static class Event {
        Window window;
        XClient client;
        int id;
        Bitmask mask;
    }

    @Override
    public String getName() { return "Present"; }

    @Override
    public byte getMajorOpcode() { return MAJOR_OPCODE; }

    @Override
    public int getNumEvents() { return 2; }

    @Override
    public int getNumErrors() { return 0; }

    @Override
    public void setFirstEventId(byte id) { this.firstEventId = id; }

    @Override
    public void setFirstErrorId(byte id) { this.firstErrorId = id; }

    @Override
    public byte getFirstEventId() { return firstEventId; }

    @Override
    public byte getFirstErrorId() { return firstErrorId; }

    private void sendIdleNotify(Window window, Pixmap pixmap, int serial, int idleFence) {
        if (idleFence != 0 && syncExtension != null) syncExtension.setTriggered(idleFence);
        synchronized (events) {
            for (int i = 0; i < events.size(); i++) {
                Event e = events.valueAt(i);
                if (e.window == window && e.mask.isSet(PresentIdleNotify.getEventMask())) {
                    e.client.sendEvent(new PresentIdleNotify(e.id, window, pixmap, serial, idleFence));
                }
            }
        }
    }

    private void sendCompleteNotify(Window window, int serial, Kind kind, Mode mode, long ust, long msc) {
        synchronized (events) {
            for (int i = 0; i < events.size(); i++) {
                Event e = events.valueAt(i);
                if (e.window == window && e.mask.isSet(PresentCompleteNotify.getEventMask())) {
                    e.client.sendEvent(new PresentCompleteNotify(e.id, window, serial, kind, mode, ust, msc));
                }
            }
        }
    }

    private static void queryVersion(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        inputStream.skip(8);

        try (XStreamLock lock = outputStream.lock()) {
            outputStream.writeByte(RESPONSE_CODE_SUCCESS);
            outputStream.writeByte((byte)0);
            outputStream.writeShort(client.getSequenceNumber());
            outputStream.writeInt(0);
            outputStream.writeInt(1);
            outputStream.writeInt(0);
            outputStream.writePad(16);
        }
    }

    private void presentPixmap(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int windowId = inputStream.readInt();
        int pixmapId = inputStream.readInt();
        int serial = inputStream.readInt();
        inputStream.skip(8);
        short xOff = inputStream.readShort();
        short yOff = inputStream.readShort();
        inputStream.skip(8);
        int idleFence = inputStream.readInt();
        inputStream.skip(client.getRemainingRequestLength());

        final Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) throw new BadWindow(windowId);

        final Pixmap pixmap = client.xServer.pixmapManager.getPixmap(pixmapId);
        if (pixmap == null) throw new BadPixmap(pixmapId);

        Drawable content = window.getContent();
        int contentDepth = content.visual.depth;
        int pixmapDepth = pixmap.drawable.visual.depth;
        boolean depthCompat = (contentDepth == pixmapDepth) ||
                ((contentDepth == 24 || contentDepth == 32) && (pixmapDepth == 24 || pixmapDepth == 32));
        if (!depthCompat) throw new BadMatch();

        final XServerRenderer xr = client.xServer.getRenderer();
        final VulkanRenderer vr = (xr instanceof VulkanRenderer) ? (VulkanRenderer) xr : null;
        final ASurfaceRenderer asr = (xr instanceof ASurfaceRenderer) ? (ASurfaceRenderer) xr : null;
        final int targetFps = this.frameRateLimit;

        long ust = System.nanoTime() / 1000;
        long msc = ust / (targetFps > 0 ? (1_000_000L / targetFps) : (1_000_000L / 60));

        if (!client.xServer.isFlatPresentationEnabled()) {
            sendCompleteNotify(window, serial, Kind.PIXMAP, Mode.SKIP, ust, msc);
            if (targetFps > 0) scheduleIdleNotify(window, pixmap, serial, idleFence, targetFps, vr);
            else sendIdleNotify(window, pixmap, serial, idleFence);
            return;
        }

        synchronized (content.renderLock) {
            if (asr != null) {
                content.setTexture(pixmap.drawable.getTexture());
                sendCompleteNotify(window, serial, Kind.PIXMAP, Mode.FLIP, ust, msc);
                if (window.attributes.isMapped()) {
                    asr.onUpdateWindowContent(window);
                }
                if (targetFps > 0) scheduleIdleNotify(window, pixmap, serial, idleFence, targetFps, vr);
                else sendIdleNotify(window, pixmap, serial, idleFence);
            } else if (vr != null && window.attributes.isMapped()) {
                sendCompleteNotify(window, serial, Kind.PIXMAP, Mode.COPY, ust, msc);
                vr.onUpdateWindowContentDirect(window, pixmap.drawable, xOff, yOff);
                if (targetFps > 0) scheduleIdleNotify(window, pixmap, serial, idleFence, targetFps, vr);
                else sendIdleNotify(window, pixmap, serial, idleFence);
            } else {
                // GL Renderer
                content.copyArea((short)0, (short)0, xOff, yOff,
                        pixmap.drawable.width, pixmap.drawable.height, pixmap.drawable);
                sendCompleteNotify(window, serial, Kind.PIXMAP, Mode.COPY, ust, msc);
                if (targetFps > 0) scheduleIdleNotify(window, pixmap, serial, idleFence, targetFps, vr);
                else sendIdleNotify(window, pixmap, serial, idleFence);
            }
        }
    }

    private void selectInput(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int eventId = inputStream.readInt();
        int windowId = inputStream.readInt();
        Bitmask mask = new Bitmask(inputStream.readInt());

        Window window = client.xServer.windowManager.getWindow(windowId);
        if (window == null) throw new BadWindow(windowId);

        if (GPUImage.isSupported() && !mask.isEmpty()) {
            Drawable content = window.getContent();
            final Texture oldTexture = content.getTexture();
            if (oldTexture != null && !(oldTexture instanceof GPUImage)) {
                XServerRenderer r = client.xServer.getRenderer();
                if (r != null)
                    r.getRendererView().queueEvent(() -> VortekRendererComponent.destroyTexture(oldTexture));
            }
            if (!(content.getTexture() instanceof GPUImage))
                content.setTexture(new GPUImage(content.width, content.height));
        }

        synchronized (events) {
            Event event = events.get(eventId);
            if (event != null) {
                if (event.window != window || event.client != client) throw new BadMatch();
                if (!mask.isEmpty()) event.mask = mask;
                else events.remove(eventId);
            } else {
                event = new Event();
                event.id = eventId;
                event.window = window;
                event.client = client;
                event.mask = mask;
                events.put(eventId, event);
            }
        }
    }

    @Override
    public void handleRequest(XClient client, XInputStream inputStream, XOutputStream outputStream) throws IOException, XRequestError {
        int opcode = client.getRequestData();
        if (syncExtension == null) syncExtension = client.xServer.getExtension(SyncExtension.MAJOR_OPCODE);

        switch (opcode) {
            case ClientOpcodes.QUERY_VERSION:
                queryVersion(client, inputStream, outputStream);
                break;
            case ClientOpcodes.PRESENT_PIXMAP:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
                    presentPixmap(client, inputStream, outputStream);
                }
                break;
            case ClientOpcodes.SELECT_INPUT:
                try (XLock lock = client.xServer.lock(XServer.Lockable.WINDOW_MANAGER)) {
                    selectInput(client, inputStream, outputStream);
                }
                break;
            default:
                throw new BadImplementation();
        }
    }
}
