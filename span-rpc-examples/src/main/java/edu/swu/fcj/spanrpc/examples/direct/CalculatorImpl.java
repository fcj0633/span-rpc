package edu.swu.fcj.spanrpc.examples.direct;

final class CalculatorImpl implements Calculator {
    @Override public int divide(int dividend, int divisor) {
        return dividend / divisor;
    }

    @Override public int add(int left, int right) {
        return left + right;
    }
}
