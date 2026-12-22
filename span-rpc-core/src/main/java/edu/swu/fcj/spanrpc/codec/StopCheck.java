package edu.swu.fcj.spanrpc.codec;

/** 调用方提供的本地推进资格检查；真实时间和生命周期语义由后续协调者接入。 */
@FunctionalInterface
public interface StopCheck {
    void checkpoint() throws CodecFailure;
}
