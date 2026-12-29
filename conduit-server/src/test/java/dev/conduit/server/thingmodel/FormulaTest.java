package dev.conduit.server.thingmodel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** 计算字段公式：运算、函数、缺测与算不出的情况、写法错误的位置。 */
class FormulaTest {

    private static final Map<String, Object> VALUES = Map.of("a", 6.0, "b", 4L, "zero", 0.0, "on", true, "text", "x");

    private static Double eval(String text) {
        return Formula.stored(text).evaluate(VALUES, null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a + b * 2 | 14", "(a + b) * 2 | 20", "a - b - 1 | 1", "a / b / 2 | 0.75", "-a + b | -2", "- -a | 6", "2 * -a | -12",
            "a > b | 1", "a <= b | 0", "a == 6 | 1", "a != 6 | 0", "on + 1 + a*0 | 2",
            "abs(b - a) | 2", "sqrt(b) | 2", "min(a, b, 9) | 4", "max(a,b) | 6", "avg(a, b) | 5", "round(a / 7, 2) | 0.86", "round(a/4) | 2",
            "if(a > b, 1, 2) | 1", "if(zero > 0, a / zero, 5) | 5", "a * .5 | 3", " a+b  | 10"})
    void evaluates(String text, double expected) {
        assertThat(eval(text)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a / zero", "sqrt(zero - a)", "a + missing", "a + text", "if(a / zero > 1, 1, 2)", "round(a, 9)",
            "if(a > b, a, missing)", "max(a, a / zero)"})
    void givesNothingWhenItCannotBeComputed(String text) {
        assertThat(eval(text)).isNull();
    }

    @Test
    void roundsHalfUpAndNeverReturnsNegativeZero() {
        assertThat(Formula.stored("a * 0.0425").evaluate(VALUES, 2)).isEqualTo(0.26);
        assertThat(1 / Formula.stored("-zero").evaluate(VALUES, 1)).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    void listsPropertiesButNotFunctions() {
        assertThat(Formula.stored("max(max, a) + a + if(on, 1, 0)").variables()).containsExactly("max", "a", "on");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a + | formulaIncomplete |", "(a | formulaIncomplete |", "a b | formulaUnexpected | 3", "a + ，b | formulaUnexpected | 5",
            "a ** 2 | formulaUnexpected | 4", "1.2.3 + a | formulaUnexpected | 1", "a > b > 1 | formulaUnexpected | 7", "exec(a) | formulaFunction | 1",
            "if(a, 1) | formulaArguments |", "abs(a, b) | formulaArguments |", "1 + 2 | formulaNoProperty |", "a; b | formulaUnexpected | 2"})
    void reportsWhereTheFormulaIsWrong(String text, String variant, Integer position) {
        Formula.SyntaxException e = catchThrowableOfType(Formula.SyntaxException.class, () -> Formula.parse(text));
        assertThat(e.variant).isEqualTo(variant);
        if (position != null) {
            assertThat(e.args[0]).isEqualTo(position);
        }
    }

    @Test
    void limitsLengthAndNesting() {
        assertThat(catchThrowableOfType(Formula.SyntaxException.class, () -> Formula.parse("a+".repeat(260) + "a")).variant).isEqualTo("formulaTooLong");
        assertThat(catchThrowableOfType(Formula.SyntaxException.class, () -> Formula.parse("(".repeat(60) + "a" + ")".repeat(60))).variant)
                .isEqualTo("formulaTooDeep");
        assertThat(eval("(".repeat(40) + "a" + ")".repeat(40))).isEqualTo(6);
    }
}
