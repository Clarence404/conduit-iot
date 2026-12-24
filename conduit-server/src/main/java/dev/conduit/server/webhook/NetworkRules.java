package dev.conduit.server.webhook;

import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * 出站地址规则（V0.7-B spec 第 6 节）：公网可用；内网只有部署时放行的网段可用；本机、链路本地（含云主机元数据地址）、组播与
 * 未指定地址永远禁止，放行列表也打不开。判断的是解析后的 IP，不看主机名。
 */
@Component
public class NetworkRules {

    /** 判断结果：PUBLIC 公网；ALLOWED 部署放行的内网；BLOCKED 禁止。 */
    public enum Verdict { PUBLIC, ALLOWED, BLOCKED }

    /** 不是公网的 IPv4 网段（私有、共享、保留、文档、测速、组播等）。 */
    private static final List<Cidr> NON_PUBLIC_V4 = cidrs("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
            "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
            "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4");
    /** IPv6 只有 2000::/3 是公网，其中再排除内嵌 IPv4 的隧道地址（6to4、Teredo，可借道访问内网）与文档网段。 */
    private static final Cidr GLOBAL_V6 = Cidr.parse("2000::/3");
    private static final List<Cidr> NON_PUBLIC_V6 = cidrs("2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20");

    /** 不在链路本地网段里的云主机元数据地址，放行了所在网段也不允许。 */
    private static final List<Cidr> METADATA = cidrs("100.100.100.200/32", "168.63.129.16/32", "fd00:ec2::254/128");

    private final List<Cidr> allowed;

    public NetworkRules(WebhookProperties props) {
        this.allowed = props.allowedNetworks().stream().map(Cidr::parse).toList();
    }

    /** 判断一个已解析的地址。 */
    public Verdict check(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress()
                || address.isMulticastAddress() || METADATA.stream().anyMatch(c -> c.contains(address))) {
            return Verdict.BLOCKED;
        }
        if (allowed.stream().anyMatch(c -> c.contains(address))) {
            return Verdict.ALLOWED;
        }
        boolean isPublic = address instanceof Inet4Address ? NON_PUBLIC_V4.stream().noneMatch(c -> c.contains(address))
                : GLOBAL_V6.contains(address) && NON_PUBLIC_V6.stream().noneMatch(c -> c.contains(address));
        return isPublic ? Verdict.PUBLIC : Verdict.BLOCKED;
    }

    private static List<Cidr> cidrs(String... texts) {
        return java.util.Arrays.stream(texts).map(Cidr::parse).toList();
    }

    /** 一个网段。 */
    record Cidr(byte[] network, int prefix) {

        /** 解析 {@code 地址/前缀长度}；只收字面地址（不做域名解析），写错抛 IllegalArgumentException（启动失败）。 */
        static Cidr parse(String text) {
            int slash = text.indexOf('/');
            String host = slash < 0 ? text : text.substring(0, slash);
            if (!host.matches("[0-9.]+|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*")) {
                throw new IllegalArgumentException("conduit.push.allowed-networks 不是合法网段：" + text);
            }
            try {
                byte[] bytes = InetAddress.getByName(host).getAddress();
                int prefix = slash < 0 ? bytes.length * 8 : Integer.parseInt(text.substring(slash + 1));
                if (prefix < 0 || prefix > bytes.length * 8) {
                    throw new IllegalArgumentException("conduit.push.allowed-networks 前缀长度不合法：" + text);
                }
                return new Cidr(bytes, prefix);
            } catch (UnknownHostException | NumberFormatException e) {
                throw new IllegalArgumentException("conduit.push.allowed-networks 不是合法网段：" + text, e);
            }
        }

        boolean contains(InetAddress address) {
            byte[] a = address.getAddress();
            if (a.length != network.length) {
                return false;
            }
            for (int i = 0; i < prefix; i++) {
                int mask = 0x80 >> (i % 8);
                if ((a[i / 8] & mask) != (network[i / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
