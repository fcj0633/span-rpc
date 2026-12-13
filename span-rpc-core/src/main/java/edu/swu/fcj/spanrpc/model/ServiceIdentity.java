package edu.swu.fcj.spanrpc.model;

/**
 * 由接口二进制名、分组和服务版本组成的逻辑身份。直接构造只校验文本，不加载接口。
 */
public record ServiceIdentity(String interfaceName, String group, String version) {
    public static final String DEFAULT_GROUP = "default";
    public static final String DEFAULT_VERSION = "1.0.0";

    public ServiceIdentity {
        validateField("interfaceName", interfaceName);
        validateField("group", group);
        validateField("version", version);
    }

    /** 使用 P0 默认分组和版本。此处不检查接口的有效业务方法集合。 */
    public static ServiceIdentity of(Class<?> serviceInterface) {
        if (serviceInterface == null || !serviceInterface.isInterface()) {
            throw new IllegalArgumentException("serviceInterface must be a non-null interface");
        }
        return new ServiceIdentity(serviceInterface.getName(), DEFAULT_GROUP, DEFAULT_VERSION);
    }

    private static void validateField(String field, String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException(field + " must be non-blank without surrounding whitespace");
        }
    }
}
