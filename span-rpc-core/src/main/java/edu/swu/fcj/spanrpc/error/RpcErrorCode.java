package edu.swu.fcj.spanrpc.error;

/** 调用者可识别的错误语义，名称独立于协议错误标识。 */
public enum RpcErrorCode {
    CONFIGURATION("Invalid configuration"),
    NOT_READY("RPC instance not ready"),
    CLOSING("RPC instance closing or closed"),
    REGISTRATION("Registration failed"),
    DISCOVERY("Service discovery unavailable"),
    NO_AVAILABLE_INSTANCE("No available instance"),
    LOAD_BALANCE("Selection policy failed"),
    CONNECTION("Connection failed"),
    SEND("Request send failed"),
    COMMUNICATION("Communication failed"),
    TIMEOUT("RPC deadline exceeded"),
    INTERRUPTED("RPC wait interrupted"),
    PROTOCOL("Invalid RPC protocol"),
    CONVERSION("RPC value conversion failed"),
    SERVICE_NOT_FOUND("Service not found"),
    METHOD_NOT_FOUND("Method not found"),
    PARAMETER("Invalid RPC arguments"),
    REMOTE_BUSINESS("Remote business failed"),
    CLIENT_RESOURCE("Client capacity unavailable"),
    SERVER_BUSY("Server capacity unavailable"),
    RESPONSE_FAILURE("Remote response failed"),
    REMOTE_FAILURE("Remote RPC failed"),
    INTERNAL("Internal RPC failure");

    private final String description;

    RpcErrorCode(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }
}
