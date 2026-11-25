package com.mkpro.tools;

import com.google.adk.tools.BaseTool;

public class ShellTools {
    public static BaseTool create() {
        return MkProTools.createRunShellTool();
    }

    public static String runCommand(String command) {
        com.mkpro.api.engine.TurnExecutionContext turnCtx =
                com.mkpro.api.engine.TurnExecutionContext.current();
        if (turnCtx != null && turnCtx.getApprovalPolicy() == com.mkpro.api.security.ApprovalPolicy.READ_ONLY) {
            return "Blocked by API READ_ONLY policy: shell execution is disabled in READ_ONLY mode";
        }
        com.mkpro.security.ShellExecutor executor = new com.mkpro.security.ShellExecutor(120, 100 * 1024);
        com.mkpro.security.ShellExecutor.ExecutionResult result = executor.execute(command);
        return result.toAgentResponse();
    }
}
