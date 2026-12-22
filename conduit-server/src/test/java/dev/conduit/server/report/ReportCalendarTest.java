package dev.conduit.server.report;

import dev.conduit.server.report.ReportCalendar.Period;
import dev.conduit.server.report.ReportCalendar.Rule;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报表周期与触发时刻（V0.6-C spec 4.2）：日 / 周 / 月周期、月末与闰年、夏令时缺口与重叠、半小时时区、UTC、停机后只取最近一次。
 */
class ReportCalendarTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    private static Rule daily(String time, ZoneId zone) {
        return new Rule(ReportFrequency.DAILY, null, LocalTime.parse(time), zone);
    }

    private static Rule monthly(ZoneId zone) {
        return new Rule(ReportFrequency.MONTHLY, null, LocalTime.of(8, 0), zone);
    }

    private static Instant at(String offsetDateTime) {
        return OffsetDateTime.parse(offsetDateTime).toInstant();
    }

    private static Instant localMidnight(String date, ZoneId zone) {
        return LocalDate.parse(date).atStartOfDay(zone).toInstant();
    }

    @Test
    void dailyShanghai() {
        Rule rule = daily("08:00", SHANGHAI);
        Instant trigger = ReportCalendar.nextTriggerAfter(rule, at("2026-12-16T00:30:00+08:00"));
        assertThat(trigger).isEqualTo(at("2026-12-16T08:00:00+08:00"));
        Period p = ReportCalendar.periodFor(rule, trigger);
        assertThat(p.start()).isEqualTo(at("2026-12-15T00:00:00+08:00"));
        assertThat(p.end()).isEqualTo(at("2026-12-16T00:00:00+08:00"));
        assertThat(p.label()).isEqualTo("2026-12-15");
        // 恰在触发时刻：下一次是明天，最近一次是它本身
        assertThat(ReportCalendar.nextTriggerAfter(rule, trigger)).isEqualTo(at("2026-12-17T08:00:00+08:00"));
        assertThat(ReportCalendar.lastTriggerAtOrBefore(rule, trigger)).isEqualTo(trigger);
        assertThat(ReportCalendar.lastTriggerAtOrBefore(rule, trigger.minusMillis(1)))
                .isEqualTo(at("2026-12-15T08:00:00+08:00"));
    }

    @Test
    void weeklyFromWednesday() {
        Rule rule = new Rule(ReportFrequency.WEEKLY, 1, LocalTime.of(9, 0), SHANGHAI);
        // 2026-12-16 是周三
        Period p = ReportCalendar.periodFor(rule, at("2026-12-16T10:00:00+08:00"));
        assertThat(p.start()).isEqualTo(localMidnight("2026-12-07", SHANGHAI));
        assertThat(p.end()).isEqualTo(localMidnight("2026-12-14", SHANGHAI));
        assertThat(p.label()).isEqualTo("2026-12-07~2026-12-13");
        // 下一次触发为下周一 09:00，周期为本周一～周日
        Instant next = ReportCalendar.nextTriggerAfter(rule, at("2026-12-16T10:00:00+08:00"));
        assertThat(next).isEqualTo(at("2026-12-21T09:00:00+08:00"));
        assertThat(ReportCalendar.periodFor(rule, next).label()).isEqualTo("2026-12-14~2026-12-20");
        assertThat(ReportCalendar.lastTriggerAtOrBefore(rule, at("2026-12-16T10:00:00+08:00")))
                .isEqualTo(at("2026-12-14T09:00:00+08:00"));
        // 周日触发的周报也报上一个完整的周一～周日（不含当天所在周）
        Rule sunday = new Rule(ReportFrequency.WEEKLY, 7, LocalTime.of(9, 0), SHANGHAI);
        Instant sun = ReportCalendar.nextTriggerAfter(sunday, at("2026-12-16T10:00:00+08:00"));
        assertThat(sun).isEqualTo(at("2026-12-20T09:00:00+08:00"));
        assertThat(ReportCalendar.periodFor(sunday, sun).label()).isEqualTo("2026-12-07~2026-12-13");
    }

    @Test
    void monthly() {
        Rule rule = monthly(SHANGHAI);
        Period nov = ReportCalendar.periodFor(rule, at("2026-12-01T08:00:00+08:00"));
        assertThat(nov.label()).isEqualTo("2026-11");
        assertThat(nov.start()).isEqualTo(localMidnight("2026-11-01", SHANGHAI));
        assertThat(nov.end()).isEqualTo(localMidnight("2026-12-01", SHANGHAI));

        Period feb2028 = ReportCalendar.periodFor(rule, at("2028-03-01T08:00:00+08:00"));
        assertThat(feb2028.label()).isEqualTo("2028-02");
        assertThat(Duration.between(feb2028.start(), feb2028.end())).isEqualTo(Duration.ofDays(29));

        Period dec = ReportCalendar.periodFor(rule, at("2027-01-01T08:00:00+08:00"));
        assertThat(dec.label()).isEqualTo("2026-12");
        assertThat(dec.start()).isEqualTo(localMidnight("2026-12-01", SHANGHAI));
        assertThat(dec.end()).isEqualTo(localMidnight("2027-01-01", SHANGHAI));

        Period jan = ReportCalendar.periodFor(rule, at("2026-02-01T08:00:00+08:00"));
        assertThat(jan.label()).isEqualTo("2026-01");
        assertThat(Duration.between(jan.start(), jan.end())).isEqualTo(Duration.ofDays(31));

        // 下一次触发为下月 1 日；月中最近一次为本月 1 日
        assertThat(ReportCalendar.nextTriggerAfter(rule, at("2026-12-16T00:00:00Z")))
                .isEqualTo(at("2027-01-01T08:00:00+08:00"));
        assertThat(ReportCalendar.lastTriggerAtOrBefore(rule, at("2026-12-16T00:00:00Z")))
                .isEqualTo(at("2026-12-01T08:00:00+08:00"));
    }

    @Test
    void berlinSpringForward() {
        Rule rule = daily("02:30", BERLIN);
        // 2026-03-29 02:30 不存在，顺延到 03:30+02:00
        Instant trigger = ReportCalendar.nextTriggerAfter(rule, at("2026-03-28T12:00:00Z"));
        assertThat(trigger).isEqualTo(at("2026-03-29T03:30:00+02:00"));
        Instant nextDay = ReportCalendar.nextTriggerAfter(rule, trigger);
        assertThat(nextDay).isEqualTo(at("2026-03-30T02:30:00+02:00"));
        Period p = ReportCalendar.periodFor(rule, nextDay);
        assertThat(p.label()).isEqualTo("2026-03-29");
        assertThat(Duration.between(p.start(), p.end())).isEqualTo(Duration.ofHours(23));
    }

    @Test
    void berlinFallBack() {
        Rule rule = daily("02:30", BERLIN);
        // 2026-10-25 02:30 出现两次，取较早的 +02:00 那次
        Instant trigger = ReportCalendar.nextTriggerAfter(rule, at("2026-10-24T12:00:00Z"));
        assertThat(trigger).isEqualTo(at("2026-10-25T02:30:00+02:00"));
        // 第二次 02:30（+01:00）不是新的触发
        assertThat(ReportCalendar.nextTriggerAfter(rule, trigger)).isEqualTo(at("2026-10-26T02:30:00+01:00"));
        assertThat(ReportCalendar.lastTriggerAtOrBefore(rule, at("2026-10-25T02:30:00+01:00"))).isEqualTo(trigger);
        Period p = ReportCalendar.periodFor(rule, at("2026-10-26T02:30:00+01:00"));
        assertThat(p.label()).isEqualTo("2026-10-25");
        assertThat(Duration.between(p.start(), p.end())).isEqualTo(Duration.ofHours(25));
    }

    @Test
    void weeklyAcrossDst() {
        Rule rule = new Rule(ReportFrequency.WEEKLY, 1, LocalTime.of(8, 0), BERLIN);
        Period p = ReportCalendar.periodFor(rule, at("2026-03-30T08:00:00+02:00"));
        assertThat(p.label()).isEqualTo("2026-03-23~2026-03-29");
        assertThat(Duration.between(p.start(), p.end())).isEqualTo(Duration.ofHours(167));
    }

    @Test
    void kolkata() {
        Rule rule = daily("08:00", ZoneId.of("Asia/Kolkata"));
        Instant trigger = ReportCalendar.nextTriggerAfter(rule, at("2026-12-15T12:00:00Z"));
        assertThat(trigger).isEqualTo(at("2026-12-16T08:00:00+05:30"));
        Period p = ReportCalendar.periodFor(rule, trigger);
        assertThat(p.start()).isEqualTo(at("2026-12-14T18:30:00Z"));
        assertThat(p.end()).isEqualTo(at("2026-12-15T18:30:00Z"));
        assertThat(p.label()).isEqualTo("2026-12-15");
    }

    @Test
    void utcZones() {
        for (String id : new String[]{"UTC", "Etc/UTC"}) {
            Rule rule = daily("00:00", ZoneId.of(id));
            Instant trigger = ReportCalendar.nextTriggerAfter(rule, at("2026-12-15T23:59:59Z"));
            assertThat(trigger).isEqualTo(at("2026-12-16T00:00:00Z"));
            Period p = ReportCalendar.periodFor(rule, trigger);
            assertThat(p.start()).isEqualTo(at("2026-12-15T00:00:00Z"));
            assertThat(p.end()).isEqualTo(at("2026-12-16T00:00:00Z"));
            assertThat(p.label()).isEqualTo("2026-12-15");
        }
    }

    @Test
    void lastTriggerAfterDowntime() {
        Rule rule = daily("08:00", SHANGHAI);
        Instant missedSince = at("2026-12-13T08:00:00+08:00");
        Instant now = at("2026-12-16T10:00:00+08:00");
        Instant last = ReportCalendar.lastTriggerAtOrBefore(rule, now);
        assertThat(last).isEqualTo(at("2026-12-16T08:00:00+08:00")).isAfter(missedSince);
        Period p = ReportCalendar.periodFor(rule, last);
        assertThat(p.label()).isEqualTo("2026-12-15");
        assertThat(ReportCalendar.nextTriggerAfter(rule, now)).isEqualTo(at("2026-12-17T08:00:00+08:00"));
    }

    @Test
    void ruleFromSchedule() {
        ReportSchedule s = new ReportSchedule();
        s.setFrequency(ReportFrequency.WEEKLY);
        s.setWeekday(3);
        s.setSendTime(LocalTime.of(7, 15));
        s.setTimezone("Europe/Berlin");
        assertThat(ReportCalendar.rule(s)).isEqualTo(new Rule(ReportFrequency.WEEKLY, 3, LocalTime.of(7, 15), BERLIN));
    }
}
