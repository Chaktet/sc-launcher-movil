package com.tungsten.fcl.sc;

public class ScHeapBudgetTest {
    public static void main(String[] args) {
        int cases = 0;
        if (ScHeapBudget.headroom(1024, 512, "alta") >= 3072 ||
                ScHeapBudget.headroom(4096, 512, "alta") != 3072 ||
                ScHeapBudget.headroom(4096, 512, "baja") != 2816)
            throw new AssertionError("Pressure warning threshold");
        for (int total : new int[]{2048, 3072, 4096, 6144, 8192, 16384}) {
            for (int minimum : new int[]{1024, 2048, 3072}) {
                for (String tier : new String[]{"baja", "media", "alta"}) {
                    int floor = Math.min(minimum, ScHeapBudget.capacity(total));
                    int last = 0;
                    for (int free = 0; free <= total; free += 128) {
                        int value = ScHeapBudget.choose(total, free, 768, false, tier, minimum, minimum + 1024);
                        if (value < floor || value < last || value > minimum + 1024 ||
                                value > ScHeapBudget.capacity(total) || (value > floor && value > free - 1280))
                            throw new AssertionError("Invalid automatic heap " + value);
                        if (ScHeapBudget.choose(total, free, 768, true, tier, minimum, minimum + 1024) != floor)
                            throw new AssertionError("Memory pressure");
                        last = value;
                        cases++;
                    }
                }
            }
        }
        if (ScHeapBudget.choose(8192, 7000, 512, false, "alta", 3072, 4096) != 4096 ||
            ScHeapBudget.choose(8192, 7000, 512, false, "baja", 3072, 4096) != 3584)
            throw new AssertionError("Tier");
        System.out.println(cases + " Android budget scenarios passed");
    }
}
