package cn.orca.vtimer;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/** Wall clock starts are local dates, not repeating 24-hour intervals. */
final class ClockLogic {
    private ClockLogic() {}

    static long day(long millis, ZoneId zone) {
        return Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay();
    }

    static long at(long day, int minute, ZoneId zone) {
        if (minute < 0 || minute >= 1440) throw new IllegalArgumentException("请检查时刻设置");
        return LocalDate.ofEpochDay(day).atTime(LocalTime.of(minute / 60, minute % 60))
                .atZone(zone).toInstant().toEpochMilli();
    }

    static long next(long now, int minute, ZoneId zone) {
        long today = day(now, zone);
        long start = at(today, minute, zone);
        return start > now ? start : at(today + 1, minute, zone);
    }

    // Monday is bit 0. A zero mask denotes one calendar day only.
    static long nextSlot(long now,int[] minutes,int mask,long onceDay,ZoneId zone){
        long today=day(now,zone);
        long first=mask==0?onceDay:today;
        for(long d=first;d<=first+(mask==0?0:7);d++){
            int bit=1<<(LocalDate.ofEpochDay(d).getDayOfWeek().getValue()-1);
            if(mask!=0 && (mask&bit)==0)continue;
            long best=Long.MAX_VALUE;
            for(int m:minutes){
                long candidate=at(d,m,zone);
                if(candidate>now && candidate<best)best=candidate;
            }
            if(best!=Long.MAX_VALUE)return best;
        }
        return 0;
    }

    static long deadline(long start, int endMinute, int minutes, ZoneId zone) {
        long stop = endMinute < 0 ? 0 : next(start, endMinute, zone);
        if (minutes <= 0) return stop;
        long durationEnd = start + minutes * 60000L;
        return stop == 0 ? durationEnd : Math.min(stop, durationEnd);
    }

    static boolean inWindow(long now, long start, long deadline) {
        return now >= start && now - start < 60000L && (deadline == 0 || now < deadline);
    }
}
