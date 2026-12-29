package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.PropertyRequest;
import dev.conduit.server.web.ItemErrorsException.ItemError;
import dev.conduit.server.web.TestErrorMessages;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ThingModelImportTest {

    private static PropertyRequest p(String id, String type) {
        return new PropertyRequest(id, id, type, null, null, null, null, null, null);
    }

    private static FormulaRules.Item reported(DataType type) {
        return new FormulaRules.Item(type, null);
    }

    private static Map<String, FormulaRules.Item> existing(int count) {
        Map<String, FormulaRules.Item> map = new HashMap<>();
        for (int i = 0; i < count; i++) {
            map.put("e" + i, reported(DataType.DOUBLE));
        }
        return map;
    }

    private static PropertyRequest computed(String id, String expression) {
        return new PropertyRequest(id, "计算 " + id, "DOUBLE", null, null, null, 1, null, null, null, expression);
    }

    private static List<String> messages(List<ItemError> errors) {
        return errors.stream().map(e -> e.identifier() + ":" + TestErrorMessages.zh(e.message())).toList();
    }

    /** 公式按导入后的整份物模型检查：可引用文件里排在后面的属性；替换导入删掉被引用的属性时整份不生效。 */
    @Test
    void formulasAreCheckedAgainstTheModelAfterImport() {
        assertThat(ThingModelImport.validate(List.of(computed("sum", "Ua + Ub"), p("Ub", "DOUBLE")),
                Map.of("Ua", reported(DataType.DOUBLE)), ImportMode.MERGE)).isEmpty();
        assertThat(messages(ThingModelImport.validate(List.of(computed("sum", "Ua + Ub"), p("Ub", "DOUBLE")),
                Map.of("Ua", reported(DataType.DOUBLE)), ImportMode.REPLACE))).containsExactly("sum:公式用到的测点不存在：Ua");
        assertThat(messages(ThingModelImport.validate(List.of(p("x", "DOUBLE")),
                Map.of("Ua", reported(DataType.DOUBLE), "sum", new FormulaRules.Item(DataType.DOUBLE, "Ua * 2")), ImportMode.REPLACE))).isEmpty();
    }

    @Test
    void rejectsBadFormulas() {
        Map<String, FormulaRules.Item> model = Map.of("Ua", reported(DataType.DOUBLE), "note", reported(DataType.TEXT),
                "sum", new FormulaRules.Item(DataType.DOUBLE, "Ua * 2"));
        assertThat(messages(ThingModelImport.validate(List.of(computed("a", "Ua +"), computed("b", "sum + 1"), computed("c", "note + Ua"),
                computed("d", "d + Ua"), computed("Ua", "1 + sum")), model, ImportMode.MERGE)))
                .contains("a:公式不完整", "b:公式不能引用计算字段：sum", "c:公式不能使用文本测点：note", "d:公式不能引用计算字段：d", "Ua:设备上报的属性不能改成计算字段");
        List<PropertyRequest> many = new ArrayList<>();
        for (int i = 0; i <= FormulaRules.MAX_COMPUTED; i++) {
            many.add(computed("c" + i, "Ua * " + i));
        }
        assertThat(messages(ThingModelImport.validate(many, Map.of("Ua", reported(DataType.DOUBLE)), ImportMode.MERGE)))
                .containsExactly("null:每个产品最多 20 个计算字段");
    }

    @Test
    void validFileHasNoErrors() {
        assertThat(ThingModelImport.validate(List.of(p("Ua", "DOUBLE"), p("on", "BOOL")),
                Map.of("Ua", reported(DataType.DOUBLE)), ImportMode.MERGE)).isEmpty();
    }

    @Test
    void collectsAllErrorsWithIdentifiers() {
        List<PropertyRequest> items = new ArrayList<>();
        items.add(p("Ua", "INT"));        // type change
        items.add(p("1bad", "DOUBLE"));   // bad identifier
        items.add(p("Ib", "DOUBLE"));
        items.add(p("Ib", "DOUBLE"));     // duplicate
        items.add(null);

        List<ItemError> errors = ThingModelImport.validate(items, Map.of("Ua", reported(DataType.DOUBLE)), ImportMode.MERGE);

        assertThat(errors).extracting(ItemError::identifier).contains("Ua", "1bad", "Ib", null);
        assertThat(errors).filteredOn(e -> "Ua".equals(e.identifier()))
                .extracting(e -> TestErrorMessages.zh(e.message())).anySatisfy(m -> assertThat(m).contains("数据类型不可修改"));
        assertThat(errors).filteredOn(e -> "Ib".equals(e.identifier()))
                .extracting(e -> TestErrorMessages.zh(e.message())).anySatisfy(m -> assertThat(m).contains("重复"));
    }

    @Test
    void mergeCountsExistingPlusNewAgainstTheLimit() {
        assertThat(ThingModelImport.validate(List.of(p("e0", "DOUBLE"), p("n1", "DOUBLE")), existing(199),
                ImportMode.MERGE)).isEmpty();
        assertThat(ThingModelImport.validate(List.of(p("n1", "DOUBLE"), p("n2", "DOUBLE")), existing(199),
                ImportMode.MERGE)).extracting(e -> TestErrorMessages.zh(e.message())).anySatisfy(m -> assertThat(m).contains("200"));
    }

    @Test
    void replaceCountsOnlyTheFile() {
        List<PropertyRequest> file = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            file.add(p("n" + i, "DOUBLE"));
        }
        assertThat(ThingModelImport.validate(file, existing(200), ImportMode.REPLACE)).isEmpty();
        file.add(p("n200", "DOUBLE"));
        assertThat(ThingModelImport.validate(file, Map.of(), ImportMode.REPLACE))
                .extracting(e -> TestErrorMessages.zh(e.message())).anySatisfy(m -> assertThat(m).contains("200"));
    }
}
