# keepalived 配置模板（只读挂载，容器启动时由 compose 中 keepalived 服务的入口用 sed 渲染到 /tmp/keepalived.conf）。
# 三台竞争同一个虚拟 IP（VIP），VRRP 单播（不依赖组播，云主机与多数虚拟化网络都能用）；对端为另外两台节点。
# VRRP 口令经入口渲染进 /tmp（容器内），不写入挂载的文件。

global_defs {
    router_id conduit-dist-node__NODE_ID__
    # 检查脚本以 root 运行，且只允许 root 可写的可执行文件（nc 来自 busybox）
    script_user root
    enable_script_security
}

# 本机 HAProxy 存活检查：每秒连一次本机 MQTT 前端端口，连续 2 次失败即把本机优先级降低 30。
# 30 大于各节点优先级的最大差值（缺省 110 / 100 / 90，差 20），保证降级后一定低于其他健康节点、VIP 让出；
# 改 NODE_PRIORITY 时保持「最大差值 < 30」
vrrp_script chk_haproxy {
    script "/usr/bin/nc -z -w 1 127.0.0.1 __DIST_MQTT_PORT__"
    interval 1
    timeout 2
    fall 2
    rise 2
    weight -30
}

vrrp_instance conduit_vip {
    # 三台都以 BACKUP 启动，按优先级选出持有者；恢复后的高优先级节点会抢回 VIP（抢占），
    # 这会让经 VIP 的设备连接再断开重连一次，见 README
    state BACKUP
    interface __VIP_INTERFACE__
    virtual_router_id __VRRP_ROUTER_ID__
    priority __NODE_PRIORITY__
    # 每秒通告一次：持有者整机失效后约 3 秒（3 次通告间隔 + 偏移）由下一台接手（spec 第 11 节：5 秒内漂移）
    advert_int 1

    unicast_src_ip __NODE_ADDR__
    unicast_peer {
        __PEER_A__
        __PEER_B__
    }

    # PASS 认证只取前 8 个字符（VRRP v2 协议限制）
    authentication {
        auth_type PASS
        auth_pass __VRRP_PASSWORD__
    }

    virtual_ipaddress {
        __VIP__/__VIP_PREFIX__ dev __VIP_INTERFACE__
    }

    track_script {
        chk_haproxy
    }
}
