package dev.conduit.collector.opcua;

/** 现场配置文件里的一个 OPC UA 登录账号。密码只留在现场，不进日志、不报给平台。 */
public record Account(String username, String password) {

    @Override
    public String toString() {
        return "Account[" + username + "]";
    }
}
