package com.agentx.ai.core.background;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 工具级后台化策略注解 — 放在工具类（或自定义 ToolCallback 实现）上，覆盖 Agent 级全局阈值。
 * 编程式替代方案是让自定义 ToolCallback 实现 {@link BackgroundAwareTool} 接口（语义一致，
 * 接口优先于注解）；{@code @Tool} 注解式工具用本注解声明。
 * <p>
 * Agent 级 {@code backgroundTasks(stageTimeoutMs)} 是未声明工具的全局默认值，可省略；
 * 本注解声明了自定义阈值（value &gt; 0）的工具无需全局配置即可单独启用后台化：
 * <ul>
 *   <li>value &gt; 0：该工具使用自定义阶段阈值（毫秒）</li>
 *   <li>value = -1：该工具永不转后台，始终前台同步执行直至完成</li>
 *   <li>value = 0（默认）：跟随全局阈值</li>
 * </ul>
 *
 * @author bigchui
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface BackgroundPolicy {

    /**
     * 阶段阈值毫秒数：&gt; 0 自定义阈值；-1 永不转后台；0 跟随全局。
     */
    long value() default 0;
}
