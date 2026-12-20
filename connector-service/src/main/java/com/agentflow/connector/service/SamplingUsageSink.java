package com.agentflow.connector.service;

/**
 * MCP sampling（反向调用模型）的用量记账出口（AF3-23）。
 * 真实实现把 sampling 的 token 记入租户及其祖先空间的 budget_ledger；月度调用次数按
 * 完成的节点计，{@code calls} 仅作调用元数据传递、不计入账本。单测可传 null 或空实现。
 */
@FunctionalInterface
public interface SamplingUsageSink {

    void record(String tenantId, int calls, int tokens);
}