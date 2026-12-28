-- 恢复后的库在启用前的整理（restore.sh 在新库上执行）。变量 redis_epoch：现有 Redis 的总线布局版本，没有为 0。
-- 1. Redis 是新的（没有布局，或版本比备份旧）：规则的处理位置在新总线上不存在，清掉位置、保留状态。
--    槽状态的 epoch 小于当前布局时，规则引擎保留状态、从头读取（CheckpointStore.load）。
--    Redis 还在时不动：规则从备份时的位置重新处理总线里的消息，备份之后的告警会补出来。
select :redis_epoch < (select greatest(coalesce((select max(epoch) from rule_slot_state), 0),
                                       coalesce((select max(epoch) from rule_stream_checkpoint), 0), 1)) as reset \gset
\if :reset
delete from rule_stream_checkpoint;
update rule_slot_state set epoch = 0, applied_id = '0-0';
\echo '规则引擎：总线是新的，保留状态、从新数据继续'
\else
\echo '规则引擎：从备份时的位置继续，总线里还有的数据会重新处理'
\endif
delete from rule_stream_lease;
delete from rule_runtime_member;
-- 2. 备份时正在执行的批量任务，备份之后很可能已经做完；自动接着跑会对设备重复下发，所以先暂停、由人确认后继续
update batch_job set state = 'PAUSED', pause_reason = 'MANUAL', lease_owner = null, lease_until = null
 where state in ('CREATED', 'RUNNING');
\echo '已暂停备份时正在执行的批量任务：' :ROW_COUNT '个'
-- 3. 数据重放的断点同样属于旧总线
update telemetry_replay_job set cancel_requested = true where state = 'RUNNING';
