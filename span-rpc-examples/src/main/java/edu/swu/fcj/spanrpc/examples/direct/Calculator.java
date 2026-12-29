package edu.swu.fcj.spanrpc.examples.direct;

/** 两个独立进程共享的业务声明。 */
public interface Calculator {
    int divide(int dividend, int divisor);
    int add(int left, int right);
}
