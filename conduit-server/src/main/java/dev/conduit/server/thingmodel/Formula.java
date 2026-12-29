package dev.conduit.server.thingmodel;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 计算字段的公式（V0.5-C）：由同一条上报里的其他测点算出一个数。
 *
 * <p>只认数字、测点名、{@code + - * /}、括号、比较和几个固定函数，没有循环和赋值，因此计算量不超过公式长度，不会卡住入库。
 * 不可变，解析一次后随物模型缓存，多线程共用。
 */
public final class Formula {

    /** 公式最长字符数。 */
    public static final int MAX_LENGTH = 500;
    /** 括号、函数与负号最多嵌套几层。 */
    static final int MAX_DEPTH = 50;

    /** 解析出错：变体用于取提示文字，参数为出错位置（从 1 起）与相关文字。 */
    static final class SyntaxException extends Exception {
        final String variant;
        final transient Object[] args;

        SyntaxException(String variant, Object... args) {
            super(variant);
            this.variant = variant;
            this.args = args;
        }
    }

    /** 算不出结果的值沿途传递，最后由 {@link #evaluate} 变成 null。 */
    @FunctionalInterface
    private interface Node {
        double eval(Map<String, Object> values);
    }

    private final String text;
    private final Node root;
    private final Set<String> variables;

    private Formula(String text, Node root, Set<String> variables) {
        this.text = text;
        this.root = root;
        this.variables = Collections.unmodifiableSet(variables);
    }

    /** 解析公式；写法有误时抛出带位置的错误。 */
    static Formula parse(String text) throws SyntaxException {
        if (text.length() > MAX_LENGTH) {
            throw new SyntaxException("formulaTooLong", MAX_LENGTH);
        }
        Parser p = new Parser(text);
        Node root = p.comparison();
        p.skipSpaces();
        if (p.pos < text.length()) {
            throw p.unexpected();
        }
        if (p.variables.isEmpty()) {
            throw new SyntaxException("formulaNoProperty");
        }
        return new Formula(text, root, p.variables);
    }

    /** 解析库里已校验过的公式；仍有误时按程序错误处理。 */
    static Formula stored(String text) {
        try {
            return parse(text);
        } catch (SyntaxException e) {
            throw new IllegalStateException("Invalid stored formula: " + e.variant, e);
        }
    }

    /** 公式用到的测点标识，按出现顺序。 */
    public Set<String> variables() {
        return variables;
    }

    /**
     * 用一条上报的测点计算。
     *
     * @param values   测点值：数字或布尔（真为 1、假为 0）
     * @param decimals 结果保留的小数位，null 为不取舍
     * @return 结果；用到的测点有一个没有、除以 0 或结果不是有限数字时为 null
     */
    public Double evaluate(Map<String, Object> values, Integer decimals) {
        for (String v : variables) {
            Object value = values.get(v);
            if (!(value instanceof Number) && !(value instanceof Boolean)) {
                return null;
            }
        }
        double r = root.eval(values);
        if (!Double.isFinite(r)) {
            return null;
        }
        // 加 0.0 把 -0.0 变成 0.0
        return decimals == null ? r + 0.0 : round(r, decimals) + 0.0;
    }

    private static double round(double v, int digits) {
        return Double.isFinite(v) ? BigDecimal.valueOf(v).setScale(digits, RoundingMode.HALF_UP).doubleValue() : v;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Formula f && f.text.equals(text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    @Override
    public String toString() {
        return text;
    }

    /** 递归下降解析：比较 → 加减 → 乘除 → 正负号 → 数字、测点、函数、括号。 */
    private static final class Parser {
        final String s;
        final Set<String> variables = new LinkedHashSet<>();
        int pos;
        int depth;

        Parser(String s) {
            this.s = s;
        }

        void skipSpaces() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        boolean take(String token) {
            skipSpaces();
            if (s.startsWith(token, pos)) {
                pos += token.length();
                return true;
            }
            return false;
        }

        SyntaxException unexpected() {
            skipSpaces();
            return pos >= s.length() ? new SyntaxException("formulaIncomplete")
                    : new SyntaxException("formulaUnexpected", pos + 1, s.substring(pos, s.offsetByCodePoints(pos, 1)));
        }

        Node comparison() throws SyntaxException {
            if (++depth > MAX_DEPTH) {
                throw new SyntaxException("formulaTooDeep", MAX_DEPTH);
            }
            Node a = sum();
            Node result = a;
            for (String op : List.of(">=", "<=", "==", "!=", ">", "<")) {
                if (take(op)) {
                    Node b = sum();
                    result = v -> compare(op, a.eval(v), b.eval(v));
                    break;
                }
            }
            depth--;
            return result;
        }

        /** 任一边算不出时结果也算不出，不当成「不成立」。 */
        private static double compare(String op, double x, double y) {
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                return Double.NaN;
            }
            boolean r = switch (op) {
                case ">=" -> x >= y;
                case "<=" -> x <= y;
                case "==" -> x == y;
                case "!=" -> x != y;
                case ">" -> x > y;
                default -> x < y;
            };
            return r ? 1 : 0;
        }

        private Node sum() throws SyntaxException {
            Node a = product();
            while (true) {
                Node left = a;
                if (take("+")) {
                    Node b = product();
                    a = v -> left.eval(v) + b.eval(v);
                } else if (take("-")) {
                    Node b = product();
                    a = v -> left.eval(v) - b.eval(v);
                } else {
                    return a;
                }
            }
        }

        private Node product() throws SyntaxException {
            Node a = unary();
            while (true) {
                Node left = a;
                if (take("*")) {
                    Node b = unary();
                    a = v -> left.eval(v) * b.eval(v);
                } else if (take("/")) {
                    Node b = unary();
                    a = v -> {
                        double d = b.eval(v);
                        return d == 0 ? Double.NaN : left.eval(v) / d;
                    };
                } else {
                    return a;
                }
            }
        }

        private Node unary() throws SyntaxException {
            boolean negative = false;
            while (true) {
                if (take("-")) {
                    negative = !negative;
                } else if (!take("+")) {
                    break;
                }
            }
            Node a = primary();
            return negative ? v -> -a.eval(v) : a;
        }

        private Node primary() throws SyntaxException {
            skipSpaces();
            if (take("(")) {
                Node inner = comparison();
                if (!take(")")) {
                    throw unexpected();
                }
                return inner;
            }
            char c = pos < s.length() ? s.charAt(pos) : 0;
            if (digit(c) || c == '.') {
                return number();
            }
            if (letter(c)) {
                int start = pos;
                while (pos < s.length() && (letter(s.charAt(pos)) || digit(s.charAt(pos)) || s.charAt(pos) == '_')) {
                    pos++;
                }
                String name = s.substring(start, pos);
                if (take("(")) {
                    return function(name, start);
                }
                variables.add(name);
                return v -> v.get(name) instanceof Boolean b ? (b ? 1 : 0) : ((Number) v.get(name)).doubleValue();
            }
            throw unexpected();
        }

        private Node number() throws SyntaxException {
            int start = pos;
            while (pos < s.length() && (digit(s.charAt(pos)) || s.charAt(pos) == '.')) {
                pos++;
            }
            String number = s.substring(start, pos);
            try {
                double value = Double.parseDouble(number);
                return v -> value;
            } catch (NumberFormatException e) {
                throw new SyntaxException("formulaUnexpected", start + 1, number);
            }
        }

        private Node function(String name, int start) throws SyntaxException {
            List<Node> args = new ArrayList<>();
            do {
                args.add(comparison());
            } while (take(","));
            if (!take(")")) {
                throw unexpected();
            }
            int n = args.size();
            Node a = args.getFirst();
            return switch (name) {
                case "abs" -> count(name, n, 1, 1, v -> Math.abs(a.eval(v)));
                case "sqrt" -> count(name, n, 1, 1, v -> Math.sqrt(a.eval(v)));
                case "round" -> count(name, n, 1, 2, v -> {
                    double digits = n == 1 ? 0 : args.get(1).eval(v);
                    return digits >= 0 && digits <= 6 && digits == Math.rint(digits) ? Formula.round(a.eval(v), (int) digits) : Double.NaN;
                });
                case "min" -> v -> args.stream().mapToDouble(x -> x.eval(v)).reduce(Double.POSITIVE_INFINITY, Math::min);
                case "max" -> v -> args.stream().mapToDouble(x -> x.eval(v)).reduce(Double.NEGATIVE_INFINITY, Math::max);
                case "avg" -> v -> args.stream().mapToDouble(x -> x.eval(v)).sum() / n;
                // 只算选中的那一支：if(x > 0, y / x, 0) 在 x 为 0 时得 0
                case "if" -> count(name, n, 3, 3, v -> {
                    double condition = a.eval(v);
                    return Double.isNaN(condition) ? condition : args.get(condition != 0 ? 1 : 2).eval(v);
                });
                default -> throw new SyntaxException("formulaFunction", start + 1, name);
            };
        }

        private static Node count(String name, int n, int min, int max, Node node) throws SyntaxException {
            if (n < min || n > max) {
                throw new SyntaxException("formulaArguments", name);
            }
            return node;
        }

        private static boolean digit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean letter(char c) {
            return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
        }
    }
}
