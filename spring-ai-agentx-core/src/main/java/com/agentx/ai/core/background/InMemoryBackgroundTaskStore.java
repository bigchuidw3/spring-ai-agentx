package com.agentx.ai.core.background;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版 {@link BackgroundTaskStore} — ConcurrentHashMap 存储，进程内有效。
 *
 * <p>适用于两种场景：单进程内登记表实例被重建后恢复未投递结果（如开发调试）；
 * 或宿主不想引入数据库时的默认选择。进程退出即丢失，跨重启持久化用
 * {@link JdbcBackgroundTaskStore}。
 *
 * @author bigchui
 */
public class InMemoryBackgroundTaskStore implements BackgroundTaskStore {

    private final Map<String, BackgroundTask> tasks = new ConcurrentHashMap<>();

    @Override
    public void save(BackgroundTask task) {
        tasks.put(task.getTaskId(), task);
    }

    @Override
    public List<BackgroundTask> loadUndelivered() {
        List<BackgroundTask> undelivered = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            if (task.isFinished() && !task.isDelivered()) {
                undelivered.add(task);
            }
        }
        undelivered.sort(Comparator.comparingLong(BackgroundTask::getCompletedAt));
        return undelivered;
    }

    @Override
    public long maxTaskSeq() {
        long max = 0;
        for (BackgroundTask task : tasks.values()) {
            max = Math.max(max, BackgroundTaskRegistry.parseTaskSeq(task.getTaskId()));
        }
        return max;
    }
}
