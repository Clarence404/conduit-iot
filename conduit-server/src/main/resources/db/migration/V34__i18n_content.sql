-- 国际化 B（spec 第 3、5 节）：只含表结构。
-- 恢复原因加宽：测点名较长时原来的 64 个字符会截断句子，截断后无法识别句式、按语言显示。
alter table alarm alter column recover_reason type varchar(256);
-- 报表运行生成时取的语言（负责人的界面语言）；附件、摘要与之后的邮件一致。空 = 中文（升级前的运行）。
alter table report_run add column locale varchar(8);
alter table report_run add constraint ck_report_run_locale check (locale in ('zh-CN', 'en'));
