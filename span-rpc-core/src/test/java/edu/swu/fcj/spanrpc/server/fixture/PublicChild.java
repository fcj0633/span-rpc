package edu.swu.fcj.spanrpc.server.fixture;

interface HiddenParent {
    String ping();
}

public interface PublicChild extends HiddenParent {}
