package dev.conduit.server.collector;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.collector.CollectorDtos.AddressesRequest;
import dev.conduit.server.collector.CollectorDtos.CollectorView;
import dev.conduit.server.collector.CollectorDtos.PointsRequest;
import dev.conduit.server.collector.CollectorDtos.PointsView;
import dev.conduit.server.collector.CollectorDtos.TestReadRequest;
import dev.conduit.server.collector.CollectorDtos.TestReadStarted;
import dev.conduit.server.collector.CollectorDtos.TestReadView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Modbus 采集接口（V1.1-B）。点表看 product.read、改 product.manage；网关的采集情况看 device.read，
 * 改地址与试读 device.manage（按路径前缀的通用规则，见 PermissionGateFilter）。修改与试读各记一行 INFO。
 */
@Tag(name = "设备")
@RestController
public class CollectorController {

    private static final Logger log = LoggerFactory.getLogger(CollectorController.class);

    private final CollectorService service;

    public CollectorController(CollectorService service) {
        this.service = service;
    }

    /** 产品的 Modbus 点表。 */
    @GetMapping("/api/v1/products/{productKey}/modbus-points")
    public PointsView points(@PathVariable String productKey) {
        return new PointsView(service.points(productKey));
    }

    /** 整份替换点表。 */
    @PutMapping("/api/v1/products/{productKey}/modbus-points")
    public PointsView replacePoints(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String productKey,
                                    @Valid @RequestBody PointsRequest request) {
        PointsView view = new PointsView(service.replacePoints(productKey, request.points()));
        log.info("Modbus points replaced: product={} count={} operator={}", productKey, view.points().size(), name(actor));
        return view;
    }

    /** 网关上采集程序的运行情况与各子设备的地址。 */
    @GetMapping("/api/v1/devices/{gatewayKey}/collector")
    public CollectorView view(@PathVariable String gatewayKey) {
        return service.view(gatewayKey);
    }

    /** 设置一批子设备的采集地址。 */
    @PutMapping("/api/v1/devices/{gatewayKey}/collector/addresses")
    public CollectorView setAddresses(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                      @Valid @RequestBody AddressesRequest request) {
        service.setAddresses(gatewayKey, request.devices());
        log.info("Modbus addresses set: gateway={} count={} operator={}", gatewayKey, request.devices().size(), name(actor));
        return service.view(gatewayKey);
    }

    /** 让采集程序马上读一次。 */
    @PostMapping("/api/v1/devices/{gatewayKey}/collector/test-reads")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TestReadStarted testRead(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                                    @RequestBody TestReadRequest request) {
        String id = service.testRead(gatewayKey, request);
        log.info("Modbus test read: gateway={} device={} operator={}", gatewayKey, request.deviceKey(), name(actor));
        return new TestReadStarted(id);
    }

    /** 试读结果；还没有回复时 done 为 false。 */
    @GetMapping("/api/v1/devices/{gatewayKey}/collector/test-reads/{id}")
    public TestReadView testReadResult(@PathVariable String gatewayKey, @PathVariable String id) {
        return service.testReadResult(gatewayKey, id);
    }

    private static String name(AuthPrincipal actor) {
        return actor == null ? null : actor.username();
    }
}
