package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceView;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 产品服务定义 REST 接口（/api/v1/products/{productKey}/services）：读需 product.read，写需 product.manage。 */
@Tag(name = "产品")
@RestController
@RequestMapping("/api/v1/products/{productKey}/services")
public class ServiceDefinitionController {

    private final ServiceDefinitionService service;

    public ServiceDefinitionController(ServiceDefinitionService service) {
        this.service = service;
    }

    /** 列出产品的全部服务（按创建顺序）。 */
    @GetMapping
    public List<ServiceView> list(@PathVariable String productKey) {
        return service.list(productKey);
    }

    /** 新增服务，成功返回 201。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ServiceView create(@PathVariable String productKey, @RequestBody ServiceRequest request) {
        return service.create(productKey, request);
    }

    /** 修改服务；路径中的 identifier 优先。 */
    @PutMapping("/{identifier}")
    public ServiceView update(@PathVariable String productKey, @PathVariable String identifier,
                              @RequestBody ServiceRequest request) {
        return service.update(productKey, identifier, request);
    }

    /** 删除服务，成功返回 204。 */
    @DeleteMapping("/{identifier}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String productKey, @PathVariable String identifier) {
        service.delete(productKey, identifier);
    }
}
