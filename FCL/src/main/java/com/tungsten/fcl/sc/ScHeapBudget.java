package com.tungsten.fcl.sc;

/** All amounts are MiB. The pack floor protects resource reloads, not an initial allocation. */
final class ScHeapBudget {
    static int capacity(int total) {
        return Math.max(512, Math.min(total - 1536, total * 7 / 10));
    }

    static int headroom(int available, int threshold, String tier) {
        int reserve = Math.max(512, threshold) + 512;
        if ("baja".equals(tier)) reserve += 256;
        return Math.max(0, available - reserve);
    }

    static int choose(int total, int available, int threshold, boolean pressure,
                      String tier, int minimum, int ideal) {
        int ceiling = Math.min(ideal, capacity(total));
        int floor = Math.min(minimum, ceiling);
        // Android shares RAM with the GPU. Keep the system warning threshold plus native buffers.
        int headroom = headroom(available, threshold, tier);
        int extra = "alta".equals(tier) ? 1024 : "media".equals(tier) ? 768 : 512;
        if (pressure) return floor;
        int target = Math.min(ceiling, Math.min(minimum + extra, headroom));
        return Math.max(floor, target / 256 * 256);
    }
}
