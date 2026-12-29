package com.tungsten.fcl.sc;

import com.tungsten.fclcore.event.Event;
import com.tungsten.fclcore.event.EventManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Host regression check against FCL's actual event channel. No Android device needed. */
public final class ScProgressTest {
    public static void main(String[] args) throws Exception {
        EventManager<Event> bus = new EventManager<>();
        Event tick = new Event(bus);
        AtomicInteger stale = new AtomicInteger();
        Consumer<Event> legacy = ev -> stale.incrementAndGet();
        bus.registerWeak(legacy);
        bus.unregister(legacy);
        bus.fireEvent(tick);
        if (stale.get() != 1) throw new AssertionError("Legacy reproduction changed");

        EventManager<Event> events = new EventManager<>();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger paints = new AtomicInteger();
        for (int i = 0; i < 100; i++) {
            ScProgress<Event> run = new ScProgress<>(events);
            run.listen(event -> {
                callbacks.incrementAndGet();
                run.render(true, paints::incrementAndGet);
            });
            events.fireEvent(tick);
            run.close();
            run.close();
            events.fireEvent(tick);
            run.render(true, paints::incrementAndGet);
        }
        if (callbacks.get() != 100 || paints.get() != 100) throw new AssertionError("Callback leaked");

        ScProgress<Event> busy = new ScProgress<>(events);
        AtomicInteger updates = new AtomicInteger();
        long start = System.nanoTime();
        for (int i = 0; i < 8035; i++) busy.render(false, updates::incrementAndGet);
        long maximum = 1 + (System.nanoTime() - start) / 250_000_000L;
        if (updates.get() < 1 || updates.get() > maximum) throw new AssertionError("Redraw bound");
        int before = updates.get();
        busy.render(true, updates::incrementAndGet);
        if (updates.get() != before + 1) throw new AssertionError("New stage delayed");
        busy.close();

        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ScProgress<Event> concurrent = new ScProgress<>(events);
        concurrent.listen(ev -> concurrent.render(true, () -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Blocked");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            callbacks.incrementAndGet();
        }));
        Thread producer = new Thread(() -> events.fireEvent(tick));
        producer.start();
        if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("No dispatch");
        Thread closer = new Thread(concurrent::close);
        closer.start();
        release.countDown();
        producer.join(5000);
        closer.join(5000);
        events.fireEvent(tick);
        if (producer.isAlive() || closer.isAlive() || callbacks.get() != 101)
            throw new AssertionError("Stop raced with dispatch");
        System.out.println("Reproduced stale weak callback. 100 clean stops, no late updates. 8035 tasks, "
                + before + " regular redraws in burst. Forced stage and concurrent stop OK.");
    }
}
