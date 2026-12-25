package dev.conduit.server.thingmodel;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import dev.conduit.server.product.Product;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ProductLookupMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 按 productKey 缓存 ProductProfile：写入后 60 秒过期，最多 10 000 项。跨租户查询。
 * 产品不存在时不缓存（由设备身份检查兜底）。修改属性、导入、修改 codec、删除产品时由服务层主动 evict；
 * 多实例下其他实例最多延迟 60 秒。读库异常原样抛出，流水线按可恢复错误原地重试。
 */
@Component
public class ThingModelCache {

    static final Duration TTL = Duration.ofSeconds(60);
    static final long MAX_SIZE = 10_000;

    private final ProductLookupMapper products;
    private final ProductPropertyMapper properties;
    private final Cache<String, ProductProfile> cache;
    /** 当前线程的直读方式，见 {@link #withLookup}；null = 照常走缓存。 */
    private final ThreadLocal<Function<String, Product>> lookup = new ThreadLocal<>();

    @Autowired
    public ThingModelCache(ProductLookupMapper products, ProductPropertyMapper properties) {
        this(products, properties, Ticker.systemTicker());
    }

    ThingModelCache(ProductLookupMapper products, ProductPropertyMapper properties, Ticker ticker) {
        this.products = products;
        this.properties = properties;
        this.cache = Caffeine.newBuilder().expireAfterWrite(TTL).maximumSize(MAX_SIZE).ticker(ticker).build();
    }

    /**
     * 按 productKey 取产品配置：命中缓存直接返回，否则读库并缓存；产品不存在返回 empty。
     */
    public Optional<ProductProfile> find(String productKey) {
        Function<String, Product> direct = lookup.get();
        if (direct != null) {
            Product product = direct.apply(productKey);
            return product == null ? Optional.empty() : Optional.of(profile(product));
        }
        return Optional.ofNullable(cache.get(productKey, this::load));
    }

    /**
     * 使该产品的缓存失效。调用方应在修改已提交之后再调用，否则可能被并发读重新缓存旧数据。
     */
    public void evict(String productKey) {
        cache.invalidate(productKey);
    }

    /**
     * 在一个租户事务里执行，期间 {@link #find} 直接读本事务看到的数据、不读也不写缓存（V0.7-C 配置导入：刚在同一事务里建的
     * 产品要能被规则引用，未提交的物模型又不能进缓存）。提交后由调用方 {@link #evict}。
     *
     * @param products 按 productKey 查本租户的产品，查不到返回 null
     */
    public <T> T withLookup(Function<String, Product> products, Supplier<T> action) {
        lookup.set(products);
        try {
            return action.get();
        } finally {
            lookup.remove();
        }
    }

    /**
     * 从库加载：先跨租户找到产品，再以产品所属租户的身份读取其属性（按 id 升序）。产品不存在返回 null。
     */
    private ProductProfile load(String productKey) {
        Product product = TenantContext.callAsSystem("pipeline-product",
                () -> products.findByKeyAnyTenant(productKey));
        if (product == null) {
            return null;
        }
        return TenantContext.callAs(product.getTenantId(), () -> profile(product));
    }

    /** 在产品所属租户的上下文中读取属性并组装。 */
    private ProductProfile profile(Product product) {
        List<ProductProperty> rows = properties.selectList(new LambdaQueryWrapper<ProductProperty>()
                .eq(ProductProperty::getProductId, product.getId()).orderByAsc(ProductProperty::getId));
        Map<String, PropertySpec> specs = new LinkedHashMap<>();
        rows.forEach(row -> specs.put(row.getIdentifier(), PropertySpec.of(row)));
        return new ProductProfile(product.getCodec(), Collections.unmodifiableMap(specs));
    }
}
