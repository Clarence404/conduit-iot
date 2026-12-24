package dev.conduit.server.web;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 识别库里已存的系统中文句子（国际化 B 第 3 节）：告警说明与恢复原因、批量任务的操作人后缀、重放失败原因等由系统按固定句式
 * 写成中文存库，显示时拆出目录键与参数，再按语言成句。新旧数据走同一条路，不改写库里的数据。
 * <p>句式与中文目录是同一份文字的两种写法：{@link Localized#stored} 会用识别结果按中文重新成句，与原文逐字相同才采用。
 * <b>改动其中任何一句中文时，旧句式必须保留</b>（库里还有按旧句式写的行），{@code StoredTextTest} 以固定样本锁住。
 * <p>中英文写法相同的句子（如「绕组温度 92 ℃ &gt; 90 ℃」）不登记，原样显示。只用于系统写的列，不得用于人写的备注与评论。
 */
final class StoredText {

    /** 一种句式：整句匹配的正则，捕获组依次为目录句子的参数。 */
    private record Rule(String key, Pattern pattern) {
    }

    private static final List<Rule> RULES = List.of(
            // 按日累计（DailyProcessor）
            rule("message.alarm.dailyAbove", "(.+) 当日累计 (.+?) > 上限 (.+)"),
            rule("message.alarm.dailyBelow", "(.+) 当日累计 (.+?) < 下限 (.+)"),
            rule("message.alarm.dailyNoData", "(.+) 当日无数据，低于下限 (.+)"),
            rule("message.alarm.dailyReached", "当日累计 (.+?) 达到下限 (.+)"),
            rule("message.alarm.dailyEnded", "当日结束，次日重新累计"),
            rule("message.alarm.stillBelow", "仍未达标（当日值 (.+)）"),
            rule("message.alarm.stillNoData", "仍未达标（当日无数据）"),
            rule("message.alarm.noData", "无数据"),
            // 阈值持续（ThresholdProcessor）：先认「不满足」，它的句尾同样可能带「持续 N 分钟」；
            // 旧版截断成「… 持续 5 分」的句子不认，显示原文
            rule("message.alarm.notMetFor", "(.+?) 不满足 (.+) 持续 (\\d+) 分钟"),
            rule("message.alarm.notMet", "(.+?) 不满足 ((?!.* 持).+)"),
            rule("message.alarm.metFor", "(.+ (?:>|≥|<|≤|=|≠) .+) 持续 (\\d+) 分钟"),
            // 离线超时（OfflineProcessor）
            rule("message.alarm.offlineFor", "设备离线超过 (\\d+) 分钟"),
            rule("message.alarm.backData", "设备有数据上报"),
            rule("message.alarm.backOnline", "设备已上线"),
            // 告警写入、手工关闭与清理任务
            rule("message.alarm.duplicateOpen", "重复开启已忽略"),
            rule("message.alarm.manualClose", "手工关闭"),
            rule("message.alarm.ruleDeleted", "规则已删除"),
            rule("message.alarm.ruleDisabled", "规则已停用"),
            rule("message.alarm.deviceDisabled", "设备已停用"),
            rule("message.alarm.deviceRetired", "设备已退役"),
            rule("message.alarm.outOfScope", "设备已不在规则范围"),
            // 批量任务下发时的操作人快照（BatchContext）
            rule("message.operator.batch", "(.+)（批量 #(\\d+)）"),
            // 数据重放失败原因（ReplayRunner）
            rule("message.replay.recordFailed", "任务记录读写失败，请查看服务端日志"),
            rule("message.replay.threadFailed", "重放线程异常终止：(.+)"),
            // 报表发送（ReportSendWorker）
            rule("message.report.contentMissing", "报表内容缺失"));

    private StoredText() {
    }

    private static Rule rule(String key, String regex) {
        return new Rule(key, Pattern.compile(regex, Pattern.DOTALL));
    }

    /** 识别句式；没有匹配的返回 null。调用方须按中文成句与原文比对后才能采用。 */
    static LocalizedMessage recognize(String text) {
        for (Rule r : RULES) {
            Matcher m = r.pattern().matcher(text);
            if (m.matches()) {
                Object[] args = new Object[m.groupCount()];
                for (int i = 0; i < args.length; i++) {
                    args[i] = m.group(i + 1);
                }
                return LocalizedMessage.of(r.key(), args);
            }
        }
        return null;
    }
}
