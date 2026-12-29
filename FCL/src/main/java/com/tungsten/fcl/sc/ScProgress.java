package com.tungsten.fcl.sc;

import com.tungsten.fclcore.event.Event;
import com.tungsten.fclcore.event.EventManager;

import java.util.function.Consumer;

/** One lifetime for a pack installation or a game launch, including cancellation. */
final class ScProgress<T extends Event> implements AutoCloseable {
    private final EventManager<T> channel;
    private Consumer<T> handler;
    private boolean closed;
    private boolean painted;
    private long last;

    ScProgress(EventManager<T> channel) {
        this.channel = channel;
    }

    /** Called once, before starting the executor. Weak registration wraps the consumer,
     * so unregistering the original consumer would keep sending updates until GC. */
    void listen(Consumer<T> handler) {
        this.handler = handler;
        channel.register(handler);
    }

    // Serialize UI submissions with close. Thousands of tiny task completions can
    // otherwise flood WebView while the phone is unpacking files.
    synchronized void render(boolean force, Runnable paint) {
        if (closed) return;
        long now = System.nanoTime();
        if (!force && painted && now - last < 250_000_000L) return;
        painted = true;
        last = now;
        paint.run();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        // fireEvent holds the channel lock while dispatching, so never hold our
        // own lock while unregistering.
        if (handler != null) channel.unregister(handler);
    }
}
