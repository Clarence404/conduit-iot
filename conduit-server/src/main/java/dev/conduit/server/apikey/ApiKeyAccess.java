package dev.conduit.server.apikey;

/** API 密钥访问级别：FULL 读写，READ_ONLY 只读；与所属用户的权限取交集。 */
public enum ApiKeyAccess {
    FULL,
    READ_ONLY
}
