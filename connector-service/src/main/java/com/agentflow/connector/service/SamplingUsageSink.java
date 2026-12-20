package com.agentflow.connector.service;

/**
 * MCP sampling（反向调用模型）的用量记账出口（AF3-23）。
 * 真实实现把调用数/token 记入租户及其祖先空间的 budget_ledger；单测可传 null 或空实现。
 */
@FunctionalInterface
public interface SamplingUsageSink {

    void record(String tenantId, int calls, int tokens);
}