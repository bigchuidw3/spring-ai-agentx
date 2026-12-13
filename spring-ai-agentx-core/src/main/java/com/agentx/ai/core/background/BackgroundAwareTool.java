package com.agentx.ai.core.background;

/**
 * 工具级后台化策略接口 — {@link BackgroundPolicy} 注解的编程式替代。
 * 自定义 ToolCallback 实现本接口即可声明该工具的阶段阈值，语义与注解一致；
 * 二者同时存在时接口优先。{@code @Tool} 注解式工具无法实现本接口，用注解声明。
 *
 * @author bigchui
 */
public interface BackgroundAwareTool {

    /**
     * 阶段阈值毫秒数：&gt; 0 自定义阈值；-1 永不转后台；0 跟随全局。
     */
    long backgroundStageTimeout();
}
