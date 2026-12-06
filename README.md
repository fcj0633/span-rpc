# SpanRPC

SpanRPC 是一个规划中的轻量级 Java RPC 框架，基于 Java 17、Netty 和 TCP，优先支持 Nacos 服务注册与发现。目标是在有限功能范围内实现正确、并发安全、资源可控、故障行为明确的远程调用。

## 当前阶段

项目处于需求定义阶段，尚未交付可运行框架。下述内容是规划目标，不代表已实现功能。

## 文档入口

- [项目文档总览](docs/README.md)
- [需求文档](docs/01-requirements/README.md)
- [技术决策记录](docs/06-decisions/技术决策记录.md)

## 开发原则

先确认需求，再进行概要设计、模块设计、实现与测试。参考 Dubbo 的设计思想，不要求兼容 Dubbo 协议。核心框架独立于 Spring，后续提供 Spring Boot 集成。
