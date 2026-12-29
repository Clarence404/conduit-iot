package dev.conduit.server.thingmodel;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.telemetry.LatestValue;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.web.ApiException;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 计算字段的试算（V0.5-C）：用一台设备最近一次上报的值算一遍，不保存任何东西。 */
@Service
public class FormulaPreviewService {

    /**
     * 试算请求。
     *
     * @param expression 公式
     * @param decimals   小数位，null 为不取舍
     * @param deviceKey  取值的设备，须属于该产品
     */
    public record PreviewRequest(String expression, Integer decimals, String deviceKey) {
    }

    /** 公式用到的一个测点及其值；这次上报里没有时为 null。 */
    public record Input(String identifier, Object value) {
    }

    /**
     * 试算结果。
     *
     * @param value  算出的值；缺测点、除以 0 时为 null
     * @param ts     所用上报的时刻；设备没有报过公式里的任何测点时为 null
     * @param inputs 公式用到的测点
     */
    public record PreviewView(Double value, Long ts, List<Input> inputs) {
    }

    private final ProductService products;
    private final ThingModelService thingModels;
    private final DeviceMapper devices;
    private final LatestValueStore latest;

    public FormulaPreviewService(ProductService products, ThingModelService thingModels, DeviceMapper devices, LatestValueStore latest) {
        this.products = products;
        this.thingModels = thingModels;
        this.devices = devices;
        this.latest = latest;
    }

    /**
     * 试算。只用同一次上报里的值（与入库一致）：取这些测点中最近的时刻，时刻更早的按没报处理。
     *
     * @throws ApiException 400 公式有误；404 产品或设备不存在；503 最新值读不到
     */
    public PreviewView preview(String productKey, PreviewRequest request) {
        Product product = products.require(productKey);
        if (request.decimals() != null && (request.decimals() < 0 || request.decimals() > 6)) {
            throw ApiException.badRequestJoined("INVALID_PROPERTY", List.of(PropertyRules.message("decimalsRange")));
        }
        Formula formula = thingModels.checkFormula(product.getId(), request.expression());
        // 设备与最新值按「读最新值」的权限取，能改物模型不等于能看所有设备的数据
        Device device = request.deviceKey() == null ? null : ScopeAccess.withPermission("telemetry.latest.read",
                () -> devices.selectOne(new LambdaQueryWrapper<Device>().eq(Device::getDeviceKey, request.deviceKey())
                        .eq(Device::getProductId, product.getId())));
        if (device == null) {
            throw ApiException.notFound("DEVICE_NOT_FOUND", "named", String.valueOf(request.deviceKey()));
        }
        Map<String, LatestValue> values;
        try {
            values = latest.get(device.getDeviceKey());
        } catch (DataAccessException e) {
            throw ApiException.unavailable("LATEST_UNAVAILABLE");
        }
        long ts = formula.variables().stream().map(values::get).filter(v -> v != null).mapToLong(LatestValue::ts).max().orElse(-1);
        Map<String, Object> used = new HashMap<>();
        List<Input> inputs = new ArrayList<>();
        for (String v : formula.variables()) {
            LatestValue value = values.get(v);
            Object same = value != null && value.ts() == ts ? value.value() : null;
            used.put(v, same);
            inputs.add(new Input(v, same));
        }
        return new PreviewView(formula.evaluate(used, request.decimals()), ts < 0 ? null : ts, inputs);
    }
}
