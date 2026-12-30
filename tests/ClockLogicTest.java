package cn.orca.vtimer;

import java.time.LocalDateTime;
import java.time.ZoneId;

/** Standalone JVM regression tests. No emulator or test framework required. */
public final class ClockLogicTest {
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    private static int passed;

    private static long time(String local, ZoneId zone) {
        return LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli();
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
        passed++;
    }

    public static void main(String[] args) {
        int[] slots={520,750};
        long fri=time("2026-12-25T08:40:00",CN),noon=time("2026-12-25T12:30:00",CN);
        long day=ClockLogic.day(fri,CN);
        check(ClockLogic.nextSlot(fri-1,slots,31,day,CN)==fri,"Friday 08:40");
        check(ClockLogic.nextSlot(fri,slots,31,day,CN)==noon,"Friday 12:30");
        check(ClockLogic.nextSlot(noon,slots,31,day,CN)==time("2026-12-28T08:40:00",CN),"weekday skips weekend");
        check(ClockLogic.nextSlot(noon,slots,96,day,CN)==time("2026-12-26T08:40:00",CN),"Saturday");
        check(ClockLogic.nextSlot(noon,slots,16,day,CN)==time("2027-01-01T08:40:00",CN),"next Friday");
        check(ClockLogic.nextSlot(noon,slots,5,day,CN)==time("2026-12-28T08:40:00",CN),"Monday Wednesday");
        check(ClockLogic.nextSlot(fri,slots,0,day,CN)==noon,"one day second slot");
        check(ClockLogic.nextSlot(noon,slots,0,day,CN)==0,"one day complete");
        long start = time("2026-12-31T23:58:00", CN);
        long midnight = time("2027-01-01T00:00:00", CN);
        int slot = 23 * 60 + 58;
        check(ClockLogic.next(start - 1, slot, CN) == start, "starts today");
        check(ClockLogic.next(start, slot, CN) == start + 86400000L, "same minute schedules tomorrow");
        check(ClockLogic.next(start, 0, CN) == midnight, "midnight rollover");
        check(ClockLogic.deadline(start, 0, 0, CN) == midnight, "wall clock only");
        check(ClockLogic.deadline(start, -1, 2, CN) == midnight, "duration only");
        check(ClockLogic.deadline(start, -1, 0, CN) == 0, "no clock deadline");
        check(ClockLogic.deadline(start, 0, 10, CN) == midnight, "clock wins");
        check(ClockLogic.deadline(start, 9, 2, CN) == midnight, "duration wins");
        check(ClockLogic.deadline(start, slot, 0, CN) == start + 86400000L, "overnight to same time");
        check(ClockLogic.deadline(start + 12000, 0, 2, CN) == midnight, "end remains precise");
        check(ClockLogic.inWindow(start, start, 0), "exact start");
        check(ClockLogic.inWindow(start + 59999, start, midnight), "brief system delay");
        check(!ClockLogic.inWindow(start - 1, start, midnight), "early alarm");
        check(!ClockLogic.inWindow(start + 60000, start, midnight), "missed start");
        check(!ClockLogic.inWindow(start + 2000, start, start + 2000), "already expired");
        ZoneId paris = ZoneId.of("Europe/Paris");
        long spring = time("2026-03-28T10:00:00", paris);
        long fall = time("2026-10-24T10:00:00", paris);
        check(ClockLogic.next(spring, 600, paris) == spring + 23 * 3600000L, "short local day");
        check(ClockLogic.next(fall, 600, paris) == fall + 25 * 3600000L, "long local day");
        check(ClockLogic.at(ClockLogic.day(start, CN), slot, paris)
                == time("2026-12-31T23:58:00", paris), "local time when traveling");
        try {
            ClockLogic.next(start, 1440, CN);
            throw new AssertionError("invalid slot accepted");
        } catch (IllegalArgumentException expected) { passed++; }
        System.out.println("ClockLogic: " + passed + " checks passed");
    }
}
