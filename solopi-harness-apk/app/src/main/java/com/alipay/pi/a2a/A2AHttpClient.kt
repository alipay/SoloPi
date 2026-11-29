package com.alipay.pi.a2a

/**
 * Transport for reaching REMOTE A2A agents over HTTP (JSON-RPC 2.0). Implemented in M10; the
 * [A2ARegistry] holds a nullable instance so local orchestration (M9) is fully functional without
 * any remote dependency — remote sends just fail fast with "not connected" until M10 wires this.
 *
 * Wire contract (A2A-spec-aligned, JSON-RPC 2.0):
 *   POST {endpoint}  body={"jsonrpc":"2.0","method":"task/send","params":{"task":{...}},"id":N}
 *   → {"jsonrpc":"2.0","result":{"task":{...,"status":"completed"|"working",...}},"id":N}
 * When the returned status is "working", poll via task/get (or consume task/streaming SSE for
 * long tasks) until a terminal status arrives, then assemble [A2ATaskResult].
 */
interface A2AHttpClient {
    /**
     * Send [task] to [card]'s endpoint and resolve to a terminal [A2ATaskResult]. Implementations
     * should follow task/get polling (or SSE streaming) when the first response is non-terminal.
     */
    suspend fun sendTask(card: A2AAgentCard, task: A2ATask): A2ATaskResult
}
