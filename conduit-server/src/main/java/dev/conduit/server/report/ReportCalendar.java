package dev.conduit.server.report;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.Objects;

/**
 * 报表计划的触发时刻与报告周期（V0.6-C spec 4.2）。纯函数，不读时钟。
 * <ul>
 *   <li>触发时刻 = 计划时区中满足频率的日期（日报每天、周报指定星期、月报每月 1 日）+ {@code sendTime}，
 *       经 {@link ZonedDateTime#of}：夏令时跳过的时刻顺延（Europe/Berlin 2026-03-29 02:30 → 03:30+02:00），
 *       重复的时刻取较早的那次（2026-10-25 02:30 取 +02:00）。</li>
 *   <li>周期 = 参照时刻在计划时区中「上一个完整周期」，左闭右开，边界一律 {@link LocalDate#atStartOfDay(ZoneId)}：
 *       日报为前一天，周报为参照日所在周之前的那个完整周一～周日，月报为上个自然月。夏令时切换日因此为 23 / 25 小时。</li>
 * </ul>
 */
public final class ReportCalendar {

    /** 查找触发时刻时最多向前 / 向后看的天数（月报最长 31 天，留足余量）。 */
    private static final int MAX_SCAN_DAYS = 400;

    private ReportCalendar() {
    }

    /**
     * 计划的触发规则。
     *
     * @param frequency 频率
     * @param weekday   周报的星期（ISO，1 = 周一），其他频率为 null
     * @param sendTime  计划时区下的本地发送时刻
     * @param zone      计划时区
     */
    public record Rule(ReportFrequency frequency, Integer weekday, LocalTime sendTime, ZoneId zone) {
        /** 校验必填字段；周报的星期必须在 1～7。 */
        public Rule {
            Objects.requireNonNull(frequency, "frequency");
            Objects.requireNonNull(sendTime, "sendTime");
            Objects.requireNonNull(zone, "zone");
            if (frequency == ReportFrequency.WEEKLY && (weekday == null || weekday < 1 || weekday > 7)) {
                throw new IllegalArgumentException("周报的 weekday 必须为 1～7");
            }
        }
    }

    /**
     * 报告周期，左闭右开。
     *
     * @param start 起点（本地 0 点）
     * @param end   终点（不含，本地 0 点）
     * @param label 标签：日 {@code 2026-12-15}，周 {@code 2026-12-07~2026-12-13}，月 {@code 2026-11}
     */
    public record Period(Instant start, Instant end, String label) {
    }

    /** 由计划行构造规则（时区按 {@link ZoneId#of} 解析，计划写入时已校验）。 */
    public static Rule rule(ReportSchedule s) {
        return new Rule(s.getFrequency(), s.getWeekday(), s.getSendTime(), ZoneId.of(s.getTimezone()));
    }

    /**
     * 严格晚于 after 的第一个触发时刻。
     *
     * @param rule  触发规则
     * @param after 参照时刻（不含）
     * @return 下一个触发时刻
     */
    public static Instant nextTriggerAfter(Rule rule, Instant after) {
        LocalDate d = LocalDate.ofInstant(after, rule.zone()).minusDays(1);
        for (int i = 0; i < MAX_SCAN_DAYS; i++, d = d.plusDays(1)) {
            if (matches(rule, d)) {
                Instant t = triggerOn(rule, d);
                if (t.isAfter(after)) {
                    return t;
                }
            }
        }
        throw new IllegalStateException("找不到下一个触发时刻: " + rule);
    }

    /**
     * 不晚于 at 的最近一个触发时刻（停机多个周期后只取最近一次）。
     *
     * @param rule 触发规则
     * @param at   参照时刻（含）
     * @return 最近一个触发时刻
     */
    public static Instant lastTriggerAtOrBefore(Rule rule, Instant at) {
        LocalDate d = LocalDate.ofInstant(at, rule.zone()).plusDays(1);
        for (int i = 0; i < MAX_SCAN_DAYS; i++, d = d.minusDays(1)) {
            if (matches(rule, d)) {
                Instant t = triggerOn(rule, d);
                if (!t.isAfter(at)) {
                    return t;
                }
            }
        }
        throw new IllegalStateException("找不到最近的触发时刻: " + rule);
    }

    /**
     * 参照时刻对应的报告周期：参照时刻在计划时区中的日期之前的上一个完整日 / 周 / 月。
     * 定时运行以触发时刻为参照；「立即运行」以现在为参照。
     *
     * @param rule      触发规则（只用频率与时区）
     * @param reference 参照时刻
     * @return 周期
     */
    public static Period periodFor(Rule rule, Instant reference) {
        ZoneId zone = rule.zone();
        LocalDate day = LocalDate.ofInstant(reference, zone);
        return switch (rule.frequency()) {
            case DAILY -> {
                LocalDate start = day.minusDays(1);
                yield period(start, day, zone, start.toString());
            }
            case WEEKLY -> {
                LocalDate thisMonday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                LocalDate start = thisMonday.minusWeeks(1);
                yield period(start, thisMonday, zone, start + "~" + thisMonday.minusDays(1));
            }
            case MONTHLY -> {
                LocalDate first = day.withDayOfMonth(1);
                LocalDate start = first.minusMonths(1);
                yield period(start, first, zone, YearMonth.from(start).toString());
            }
        };
    }

    private static Period period(LocalDate start, LocalDate endExclusive, ZoneId zone, String label) {
        return new Period(start.atStartOfDay(zone).toInstant(), endExclusive.atStartOfDay(zone).toInstant(), label);
    }

    /** 该本地日期是否是触发日。 */
    private static boolean matches(Rule rule, LocalDate d) {
        return switch (rule.frequency()) {
            case DAILY -> true;
            case WEEKLY -> d.getDayOfWeek().getValue() == rule.weekday();
            case MONTHLY -> d.getDayOfMonth() == 1;
        };
    }

    /** 该日期的触发时刻：缺口顺延、重叠取较早（{@link ZonedDateTime#of} 的规则）。 */
    private static Instant triggerOn(Rule rule, LocalDate d) {
        return ZonedDateTime.of(d, rule.sendTime(), rule.zone()).toInstant();
    }
}
