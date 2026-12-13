package edu.swu.fcj.spanrpc.model;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/** 方法查找键，按声明顺序保存擦除后各参数的 Class.getName() 结果。 */
public record MethodSignature(String methodName, List<String> parameterTypeNames) {
    public MethodSignature {
        validateName("methodName", methodName);
        if (parameterTypeNames == null) {
            throw new IllegalArgumentException("parameterTypeNames must not be null");
        }
        for (String typeName : parameterTypeNames) {
            validateName("parameterTypeNames entry", typeName);
        }
        parameterTypeNames = List.copyOf(parameterTypeNames);
    }

    /** 只提取声明签名，远程业务方法的局部资格由 MethodDescriptor 校验。 */
    public static MethodSignature from(Method method) {
        if (method == null) {
            throw new IllegalArgumentException("method must not be null");
        }
        List<String> names = Arrays.stream(method.getParameterTypes())
                .map(Class::getName)
                .toList();
        return new MethodSignature(method.getName(), names);
    }

    private static void validateName(String field, String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(field + " must be non-blank without surrounding whitespace");
        }
    }
}
