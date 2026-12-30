package dev.conduit.server.collector;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.collector.CollectorDtos.CollectorView;
import dev.conduit.server.collector.CollectorDtos.TestReadStarted;
import dev.conduit.server.collector.OpcUaDtos.BrowseRequest;
import dev.conduit.server.collector.OpcUaDtos.NodesRequest;
import dev.conduit.server.collector.OpcUaDtos.NodesView;
import dev.conduit.server.collector.OpcUaDtos.OpcUaAddressesRequest;
import dev.conduit.server.collector.OpcUaDtos.OpcUaReadRequest;
import dev.conduit.server.collector.OpcUaDtos.ResultView;
import dev.conduit.server.collector.OpcUaDtos.ServerOption;
import dev.conduit.server.collector.OpcUaDtos.ServerSpec;
import dev.conduit.server.product.ProductService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * OPC UA 采集接口（V1.1-C）。权限与 Modbus 相同：点表看 product.read、改 product.manage；其余看 device.read，
 * 改与试连、浏览、试读 device.manage。连接与运行情况随 {@code GET /devices/{gateway}/collector} 返回。
 */
@Tag(name = "设备")
@RestController
public class OpcUaController {

    private static final Logger log = LoggerFactory.getLogger(OpcUaController.class);
    private static final String BASE = "/api/v1/devices/{gatewayKey}/collector";

    private final OpcUaService service;
    private final CollectorService collectors;
    private final ProductService products;

    public OpcUaController(OpcUaService service, CollectorService collectors, ProductService products) {
        this.service = service;
        this.collectors = collectors;
        this.products = products;
    }

    /** 产品的 OPC UA 点表。 */
    @GetMapping("/api/v1/products/{productKey}/opcua-points")
    public NodesView points(@PathVariable String productKey) {
        return new NodesView(service.points(productKey));
    }

    /** 整份替换点表。 */
    @PutMapping("/api/v1/products/{productKey}/opcua-points")
    public NodesView replacePoints(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                                   @Valid @RequestBody NodesRequest request) {
        NodesView view = new NodesView(service.replacePoints(productKey, request.points()));
        log.info("OPC UA points replaced: product={} count={} operator={}", productKey, view.points().size(), name(actor));
        return view;
    }

    /** 给产品配点表时可以浏览的连接。 */
    @GetMapping("/api/v1/products/{productKey}/opcua-servers")
    public List<ServerOption> serverOptions(@PathVariable String productKey) {
        products.require(productKey);
        return service.serverOptions();
    }

    /** 添加一个连接。 */
    @PostMapping(BASE + "/opcua-servers")
    @ResponseStatus(HttpStatus.CREATED)
    public CollectorView createServer(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                      @RequestBody ServerSpec request) {
        long id = service.createServer(gatewayKey, request);
        log.info("OPC UA server created: gateway={} id={} operator={}", gatewayKey, id, name(actor));
        return collectors.view(gatewayKey);
    }

    /** 修改连接，包括信任证书。 */
    @PutMapping(BASE + "/opcua-servers/{id}")
    public CollectorView updateServer(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                      @PathVariable long id, @RequestBody ServerSpec request) {
        service.updateServer(gatewayKey, id, request);
        log.info("OPC UA server updated: gateway={} id={} operator={}", gatewayKey, id, name(actor));
        return collectors.view(gatewayKey);
    }

    /** 删除没有设备在用的连接。 */
    @DeleteMapping(BASE + "/opcua-servers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteServer(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                             @PathVariable long id) {
        service.deleteServer(gatewayKey, id);
        log.info("OPC UA server deleted: gateway={} id={} operator={}", gatewayKey, id, name(actor));
    }

    /** 设置一批子设备用哪个连接。 */
    @PutMapping(BASE + "/opcua-addresses")
    public CollectorView setAddresses(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                      @Valid @RequestBody OpcUaAddressesRequest request) {
        service.setAddresses(gatewayKey, request.devices());
        log.info("OPC UA addresses set: gateway={} count={} operator={}", gatewayKey, request.devices().size(), name(actor));
        return collectors.view(gatewayKey);
    }

    /** 试连一个服务器，返回它的证书供确认。 */
    @PostMapping(BASE + "/opcua-tests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TestReadStarted test(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                @RequestBody ServerSpec request) {
        TestReadStarted started = new TestReadStarted(service.test(gatewayKey, request));
        log.info("OPC UA connection test: gateway={} operator={}", gatewayKey, name(actor));
        return started;
    }

    /** 浏览服务器的一层节点。 */
    @PostMapping(BASE + "/opcua-browses")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TestReadStarted browse(@PathVariable String gatewayKey, @RequestBody BrowseRequest request) {
        return new TestReadStarted(service.browse(gatewayKey, request));
    }

    /** 让采集程序马上读一次。 */
    @PostMapping(BASE + "/opcua-reads")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TestReadStarted read(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                @RequestBody OpcUaReadRequest request) {
        TestReadStarted started = new TestReadStarted(service.read(gatewayKey, request));
        log.info("OPC UA test read: gateway={} device={} operator={}", gatewayKey, request.deviceKey(), name(actor));
        return started;
    }

    /** 试连、浏览或试读的结果；还没有回复时 done 为 false。 */
    @GetMapping(BASE + "/opcua-results/{id}")
    public ResultView result(@PathVariable String gatewayKey, @PathVariable String id) {
        return service.result(gatewayKey, id);
    }

    private static String name(AuthPrincipal actor) {
        return actor == null ? null : actor.username();
    }
}
