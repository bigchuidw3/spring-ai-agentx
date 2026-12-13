package com.agentx.ai.core.background;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallback;

import java.lang.reflect.Field;

/**
 * 工具级后台化策略解析 — 从 {@link BackgroundAwareTool} 接口或 {@link BackgroundPolicy}
 * 注解读出工具的阶段阈值。
 * <p>
 * 两种声明方式语义一致（接口优先于注解），覆盖两类工具：
 * <ul>
 *   <li>自定义 ToolCallback 实现：直接实现接口或标类注解</li>
 *   <li>{@code @Tool} 注解式工具：经 {@code ToolCallbacks.from(Object)} 包装为
 *       MethodToolCallback，底层实例未公开，反射取出后读其类上的注解</li>
 * </ul>
 * 取不到声明或反射不可用时返回全局阈值，行为安全退化。
 *
 * @author bigchui
 */
public final class BackgroundPolicies {

    private static final Logger log = LoggerFactory.getLogger(BackgroundPolicies.class);

    /** MethodToolCallback 底层工具实例的字段（缓存，避免重复反射查找）。 */
    private static volatile Field toolObjectField;

    private BackgroundPolicies() {
    }

    /**
     * 读取工具声明的策略值：接口优先于注解；无声明返回 0（跟随全局）。
     * 注解查找沿类继承链向上（父类声明的策略对子类生效）。
     */
    public static long declaredStageTimeout(ToolCallback callback) {
        if (callback instanceof BackgroundAwareTool aware) {
            return aware.backgroundStageTimeout();
        }
        BackgroundPolicy policy = findAnnotation(callback.getClass());
        if (policy != null) {
            return policy.value();
        }
        Object toolObject = toolObjectOf(callback);
        if (toolObject instanceof BackgroundAwareTool aware) {
            return aware.backgroundStageTimeout();
        }
        if (toolObject != null) {
            policy = findAnnotation(toolObject.getClass());
            if (policy != null) {
                return policy.value();
            }
        }
        return 0;
    }

    /** 沿类继承链向上查找 {@link BackgroundPolicy} 注解（getAnnotation 不查父类）。 */
    private static BackgroundPolicy findAnnotation(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            BackgroundPolicy policy = current.getAnnotation(BackgroundPolicy.class);
            if (policy != null) {
                return policy;
            }
        }
        return null;
    }

    /**
     * 解析工具的有效阶段阈值：声明值 &gt; 0 为自定义阈值，&lt; 0 表示永不转后台，
     * 0（未声明或缺省）跟随全局。
     */
    public static long resolveStageTimeout(ToolCallback callback, long globalTimeoutMs) {
        long declared = declaredStageTimeout(callback);
        return declared != 0 ? declared : globalTimeoutMs;
    }

    /**
     * 工具是否主动声明了启用后台化（声明值 &gt; 0）。
     * 全局阈值未配置时，据此判定是否需要创建登记表。
     */
    public static boolean hasPositivePolicy(ToolCallback callback) {
        return declaredStageTimeout(callback) > 0;
    }

    /** 反射取出 MethodToolCallback 包装的底层工具实例；其余类型或反射失败返回 null。 */
    private static Object toolObjectOf(ToolCallback callback) {
        if (!(callback instanceof MethodToolCallback)) {
            return null;
        }
        try {
            Field field = toolObjectField;
            if (field == null) {
                field = MethodToolCallback.class.getDeclaredField("toolObject");
                field.setAccessible(true);
                toolObjectField = field;
            }
            return field.get(callback);
        } catch (Exception e) {
            log.debug("读取 MethodToolCallback 底层工具实例失败，工具级后台化策略退化为全局阈值: {}", e.getMessage());
            return null;
        }
    }
}
