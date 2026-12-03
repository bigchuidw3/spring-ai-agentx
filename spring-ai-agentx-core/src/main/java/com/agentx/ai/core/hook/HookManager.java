package com.agentx.ai.core.hook;

import com.agentx.ai.core.context.ContextOverflowException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Hook 注册表与触发器。
 *
 * <p>按 priority 降序排列 Hook，依次调用 onEvent。单个 Hook 抛异常只记录日志，
 * 不影响主流程和其他 Hook（例外：{@link ContextOverflowException} 向上透传，终止本轮）。
 * 无 Hook 时所有调用零开销短路。
 *
 * @author bigchui
 */
public class HookManager {

    private static final Logger log = LoggerFactory.getLogger(HookManager.class);

    private final List<AgentHook> hooks;
    private final boolean empty;

    public static final HookManager EMPTY = new HookManager(List.of());

    public HookManager(List<AgentHook> hooks) {
        if (hooks == null || hooks.isEmpty()) {
            this.hooks = List.of();
            this.empty = true;
        } else {
            List<AgentHook> sorted = new ArrayList<>(hooks);
            sorted.sort(Comparator.comparingInt(AgentHook::priority).reversed());
            this.hooks = List.copyOf(sorted);
            this.empty = false;
        }
    }

    public boolean isEmpty() {
        return empty;
    }

    /**
     * 依次调用所有 Hook 处理事件，传播可修改事件的变更。
     *
     * @param event 原始事件
     * @return 处理后的事件（可能被 Hook 修改）
     */
    @SuppressWarnings("unchecked")
    public <T extends HookEvent> T fireEvent(T event) {
        if (empty) {
            return event;
        }
        HookEvent current = event;
        for (AgentHook hook : hooks) {
            try {
                HookEvent result = hook.onEvent(current);
                if (result != null) {
                    current = result;
                }
            } catch (ContextOverflowException e) {
                // 压缩守卫的物理无解信号必须终止本轮（重试必然复现超窗），
                // 不属于 hook 自身失败，不参与 hook 容错
                throw e;
            } catch (Exception e) {
                log.error("Hook [{}] 执行失败: {}", hook.getClass().getSimpleName(), e.getMessage(), e);
            }
        }
        return (T) current;
    }
}
