package dev.conduit.server.web;

/**
 * 标记接口：流式写出（CSV 导出、报表下载、OTA 固件下载）开始后无法完成时抛出的异常。
 * {@link GlobalExceptionHandler} 的兜底处理器遇到实现本接口的异常一律原样重抛、不记日志（抛出方已记 ERROR），
 * 由容器处理：响应已提交时立即断开连接，客户端得到不完整的响应；尚未提交时容器丢弃缓冲并返回 500。
 * 绝不能转成 problem+json（会混进已写出的内容之后）。
 */
public interface StreamAbortedException {
}
