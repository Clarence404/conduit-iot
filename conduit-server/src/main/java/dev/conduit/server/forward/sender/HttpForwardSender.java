package dev.conduit.server.forward.sender;

import dev.conduit.server.forward.DataForward;
import dev.conduit.server.webhook.WebhookDispatcher;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import org.springframework.stereotype.Component;

import java.net.URI;

/** 以 HTTP POST 转发：请求头、签名、地址检查与事件推送完全相同，一批一个请求。 */
@Component
public class HttpForwardSender implements ForwardSender {

    private final WebhookDispatcher http;

    public HttpForwardSender(WebhookDispatcher http) {
        this.http = http;
    }

    @Override
    public DataForward.Type type() {
        return DataForward.Type.HTTP;
    }

    @Override
    public Result send(DataForward f, Credentials c, Batch b) {
        // 编号、事件与租户编码都是受控字符，不需要转义；数据本身已是 JSON
        String body = "{\"id\":\"" + b.id() + "\",\"event\":\"" + b.event() + "\",\"tenant\":\"" + b.tenant()
                + "\",\"records\":[" + String.join(",", b.records()) + "]}";
        return http.post(URI.create(f.getUrl()), c.secret(), c.previous(), c.authorization(), b.id(), b.event(), body);
    }
}
