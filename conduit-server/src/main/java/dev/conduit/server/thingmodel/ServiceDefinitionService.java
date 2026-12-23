package dev.conduit.server.thingmodel;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceView;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.LocalizedMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 产品服务定义（可下发的命令）的增删改查。服务不属于 {@link ThingModelCache}（流水线只用属性），故无需清缓存。
 * 每次新增、修改、删除记一行 INFO，只含产品与服务标识，不记参数。
 */
@Service
public class ServiceDefinitionService {

    private static final Logger log = LoggerFactory.getLogger(ServiceDefinitionService.class);

    private final ProductService products;
    private final ProductMapper productMapper;
    private final ServiceDefinitionMapper services;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ServiceDefinitionService(ProductService products, ProductMapper productMapper,
                                    ServiceDefinitionMapper services, TransactionTemplate tx, Clock clock) {
        this.products = products;
        this.productMapper = productMapper;
        this.services = services;
        this.tx = tx;
        this.clock = clock;
    }

    /** 列出产品的全部服务，按创建顺序。产品不存在抛 404。 */
    public List<ServiceView> list(String productKey) {
        return rows(products.require(productKey).getId()).stream().map(ServiceView::of).toList();
    }

    /**
     * 新增服务。校验失败抛 400；在事务内先锁产品行再检查标识重复（409），与属性新增一致，并发新增不会重复。
     */
    public ServiceView create(String productKey, ServiceRequest request) {
        Product product = products.require(productKey);
        requireValid(request);
        ServiceDefinition created = tx.execute(status -> {
            productMapper.lockById(product.getId());
            if (findRow(product.getId(), request.identifier()) != null) {
                throw ApiException.conflict("SERVICE_EXISTS", null, request.identifier());
            }
            ServiceDefinition row = new ServiceDefinition();
            row.setProductId(product.getId());
            row.setIdentifier(request.identifier());
            ServiceRules.apply(request, row);
            services.insert(row);
            return services.selectById(row.getId());
        });
        log.info("Service created: product={} service={}", productKey, request.identifier());
        return ServiceView.of(created);
    }

    /** 修改服务；标识取路径参数。服务不存在抛 404，字段不合法抛 400。 */
    public ServiceView update(String productKey, String identifier, ServiceRequest request) {
        Product product = products.require(productKey);
        ServiceRequest effective = request.withIdentifier(identifier);
        requireValid(effective);
        ServiceDefinition row = requireRow(product.getId(), identifier);
        ServiceRules.apply(effective, row);
        row.setUpdatedAt(OffsetDateTime.now(clock));
        services.updateById(row);
        log.info("Service updated: product={} service={}", productKey, identifier);
        return ServiceView.of(services.selectById(row.getId()));
    }

    /** 删除服务；不存在抛 404。已下发的历史指令不受影响。 */
    public void delete(String productKey, String identifier) {
        Product product = products.require(productKey);
        services.deleteById(requireRow(product.getId(), identifier).getId());
        log.info("Service deleted: product={} service={}", productKey, identifier);
    }

    /** 按产品与服务标识查找定义（下发指令时使用）；产品不存在抛 404，服务不存在返回空。 */
    public Optional<ServiceDefinition> find(String productKey, String identifier) {
        return Optional.ofNullable(findRow(products.require(productKey).getId(), identifier));
    }

    /** 校验不通过时把全部错误合成一条 400 {@code INVALID_SERVICE}（按请求语言用分号连接）。 */
    private static void requireValid(ServiceRequest request) {
        List<LocalizedMessage> errors = ServiceRules.check(request);
        if (!errors.isEmpty()) {
            throw ApiException.badRequestJoined("INVALID_SERVICE", errors);
        }
    }

    private List<ServiceDefinition> rows(long productId) {
        return services.selectList(new LambdaQueryWrapper<ServiceDefinition>()
                .eq(ServiceDefinition::getProductId, productId).orderByAsc(ServiceDefinition::getId));
    }

    private ServiceDefinition findRow(long productId, String identifier) {
        return services.selectOne(new LambdaQueryWrapper<ServiceDefinition>()
                .eq(ServiceDefinition::getProductId, productId).eq(ServiceDefinition::getIdentifier, identifier));
    }

    private ServiceDefinition requireRow(long productId, String identifier) {
        ServiceDefinition row = findRow(productId, identifier);
        if (row == null) {
            throw ApiException.notFound("SERVICE_NOT_FOUND", "named", identifier);
        }
        return row;
    }
}
