-- V0.6-B 告警工作台（只含表结构）：指派、评论、手工关闭与重新打开、指派邮件的发件箱字段
alter table alarm add column assignee_user_id bigint;
alter table alarm add column assigned_at timestamptz;
alter table alarm add column closed_by_name varchar(64);   -- 手工关闭的操作人；自动关闭（确认 + 恢复）为空
alter table alarm add constraint fk_alarm_assignee foreign key (assignee_user_id) references app_user (id) on delete set null;
create index idx_alarm_assignee on alarm (tenant_id, assignee_user_id) where assignee_user_id is not null and closed_at is null;

alter table alarm_event alter column note type varchar(1000);
alter table alarm_event drop constraint ck_alarm_event_kind;
alter table alarm_event add constraint ck_alarm_event_kind
    check (kind in ('OPENED', 'RECOVERED', 'ACKNOWLEDGED', 'CLOSED', 'NOTE', 'ASSIGNED', 'UNASSIGNED', 'COMMENT', 'REOPENED'));

alter table alarm_notification drop constraint ck_alarm_notification_event;
alter table alarm_notification add constraint ck_alarm_notification_event
    check (event in ('OPENED', 'RECOVERED', 'DIGEST', 'ASSIGNED'));
alter table alarm_notification add column recipient_user_id bigint;     -- 只用于 ASSIGNED：收件人固定为被指派人
alter table alarm_notification add column assigned_by_name varchar(64);  -- 只用于 ASSIGNED：操作人（邮件正文用）
alter table alarm_notification add column assign_note varchar(256);      -- 只用于 ASSIGNED：指派备注（邮件正文用）
