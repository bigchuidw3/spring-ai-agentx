package com.agentx.ai.core.background;

import java.util.List;

/**
 * 后台任务存储 — {@link BackgroundTaskRegistry} 的持久化扩展点。
 *
 * <p>登记表以内存对象为运行时事实源（volatile 状态、CAS 恰好一次投递、完成唤醒等
 * 并发语义都在 {@link BackgroundTask} 上），本接口只承担两件事：
 * <ul>
 *   <li><b>写入穿透</b>：登记、完成、投递时同步落存</li>
 *   <li><b>重启恢复</b>：登记表构造时加载已完成未投递的任务，服务重启后结果不丢</li>
 * </ul>
 *
 * <p>存储只增不删：落存的任务记录是执行档案（审计、溯源），生命周期独立于内存登记表的
 * 驱逐策略——内存里驱逐只是腾出运行时对象，不删除历史记录。需要清理历史数据时由宿主
 * 按自身留存策略处理，框架不代劳。
 *
 * <p>框架内置 {@link InMemoryBackgroundTaskStore}（进程内，重启丢失）与
 * {@link JdbcBackgroundTaskStore}（数据库表，跨重启恢复）两种实现，
 * 宿主也可自行扩展（如 Redis）。
 *
 * @author bigchui
 */
public interface BackgroundTaskStore {

    /**
     * 保存任务全量快照（按 taskId upsert）。登记、完成、投递时由登记表调用。
     */
    void save(BackgroundTask task);

    /**
     * 加载所有已完成且未投递的任务（按完成时间升序），供登记表构造时恢复。
     * RUNNING 状态的任务不返回：其持有进程要么仍在运行（内存对象是事实源），
     * 要么已随进程退出终止（工具线程不存在了，无法恢复执行）。
     */
    List<BackgroundTask> loadUndelivered();

    /**
     * 已落存任务号的最大序号，登记表用它续号，保证服务重启后新任务号不与历史记录重复
     * （重复会命中原记录的 upsert 键，覆盖别的会话的任务档案）。无历史记录时返回 0。
     */
    long maxTaskSeq();
}
