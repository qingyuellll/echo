package com.echo.mq;

import cn.hutool.core.util.StrUtil;
import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.client.CanalConnectors;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.echo.component.ShowCacheInvalidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.net.InetSocketAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Canal binlog 缓存失效订阅器
 * <p>
 * 职责：订阅 MySQL binlog 中的 tb_show 行变更，在事务提交产生 binlog 之后失效演出相关缓存。
 * 数据库任何写入路径（update、updateById、定时发布、数据修复脚本、直接 SQL）都会产生 binlog，
 * 因此该订阅器是应用层提交后失效之外的一致性兜底：
 * 1. 应用层 afterCommit 回调负责低延迟失效；
 * 2. Canal 订阅 binlog 负责覆盖所有写库入口并补偿应用侧失效消息丢失；
 * 3. 失效动作复用 {@link ShowCacheInvalidator}，包含本地 Caffeine、Redis、即时广播与延时二次删除。
 * <p>
 * 通过 echo.canal.enabled 控制启用，Canal 不可用时后台线程按固定间隔重连，业务读写保持可用。
 *
 * @author echo
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "echo.canal.enabled", havingValue = "true")
public class CanalShowBinlogSubscriber {

    /** 监听的演出表 */
    private static final String SHOW_TABLE = "tb_show";
    /** 演出主键列 */
    private static final String ID_COLUMN = "id";

    @Value("${echo.canal.host:127.0.0.1}")
    private String host;

    @Value("${echo.canal.port:11111}")
    private int port;

    @Value("${echo.canal.destination:echo}")
    private String destination;

    @Value("${echo.canal.username:}")
    private String username;

    @Value("${echo.canal.password:}")
    private String password;

    /** 订阅过滤表达式，格式：schema.table，正则匹配 */
    @Value("${echo.canal.filter:echo\\.tb_show}")
    private String filter;

    /** 单次拉取的最大消息条数 */
    @Value("${echo.canal.batch-size:200}")
    private int batchSize;

    /** 无消息时的空闲等待毫秒数 */
    @Value("${echo.canal.idle-sleep-ms:200}")
    private long idleSleepMs;

    /** 连接异常后的重连间隔毫秒数 */
    @Value("${echo.canal.reconnect-interval-ms:5000}")
    private long reconnectIntervalMs;

    @Resource
    private ShowCacheInvalidator showCacheInvalidator;

    /** 运行标记 */
    private volatile boolean running = true;

    /** 订阅工作线程 */
    private Thread workerThread;

    /** 当前连接 */
    private volatile CanalConnector connector;

    @PostConstruct
    public void start() {
        workerThread = new Thread(this::runLoop, "canal-show-cache-subscriber");
        workerThread.setDaemon(true);
        workerThread.start();
        log.info("[Canal] 订阅线程已启动，server:{}:{}, destination:{}, filter:{}",
                host, port, destination, filter);
    }

    @PreDestroy
    public void stop() {
        running = false;
        disconnectQuietly();
        if (workerThread != null) {
            workerThread.interrupt();
        }
        log.info("[Canal] 订阅线程已停止");
    }

    /**
     * 订阅主循环：连接、订阅、拉取、处理、确认；异常时回滚并重连
     */
    private void runLoop() {
        while (running) {
            try {
                connector = CanalConnectors.newSingleConnector(
                        new InetSocketAddress(host, port), destination, username, password);
                connector.connect();
                connector.subscribe(filter);
                // 从客户端记录的最后一次确认位点继续消费，避免重启期间遗漏 binlog
                connector.rollback();
                log.info("[Canal] 已连接并订阅，destination:{}, filter:{}", destination, filter);

                consumeLoop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.info("[Canal] 订阅线程被中断，退出循环");
                return;
            } catch (Exception e) {
                log.warn("[Canal] 连接或消费异常，{}ms后重连，error:{}", reconnectIntervalMs, e.getMessage());
                sleepQuietly(reconnectIntervalMs);
            } finally {
                disconnectQuietly();
            }
        }
    }

    /**
     * 拉取消息并逐批处理，处理成功后确认位点，失败时回滚位点等待重投
     */
    private void consumeLoop() throws InterruptedException {
        while (running) {
            Message message = connector.getWithoutAck(batchSize);
            long batchId = message.getId();
            List<CanalEntry.Entry> entries = message.getEntries();
            if (batchId == -1 || entries == null || entries.isEmpty()) {
                Thread.sleep(idleSleepMs);
                continue;
            }
            try {
                handleEntries(entries);
                connector.ack(batchId);
            } catch (Exception e) {
                log.error("[Canal] 批次处理失败，回滚位点等待重投，batchId:{}, error:{}",
                        batchId, e.getMessage(), e);
                connector.rollback(batchId);
                Thread.sleep(idleSleepMs);
            }
        }
    }

    /**
     * 解析 binlog 条目，提取发生变更的演出ID并触发缓存失效
     *
     * @param entries Canal 消息条目
     * @return 本批次触发缓存失效的演出ID集合
     */
    public Set<Long> handleEntries(List<CanalEntry.Entry> entries) {
        Set<Long> showIds = new LinkedHashSet<>();
        if (entries == null || entries.isEmpty()) {
            return showIds;
        }

        for (CanalEntry.Entry entry : entries) {
            if (!isShowRowChange(entry)) {
                continue;
            }
            try {
                CanalEntry.RowChange rowChange = CanalEntry.RowChange.parseFrom(entry.getStoreValue());
                if (rowChange.getIsDdl()) {
                    continue;
                }
                collectChangedShowIds(rowChange, showIds);
            } catch (Exception e) {
                log.warn("[Canal] binlog 条目解析失败，table:{}, error:{}",
                        entry.getHeader().getTableName(), e.getMessage());
            }
        }

        for (Long showId : showIds) {
            showCacheInvalidator.invalidateNow(showId);
            log.info("[Canal] 检测到 tb_show 变更，已触发缓存失效，showId:{}", showId);
        }
        return showIds;
    }

    /**
     * 判断条目是否为 tb_show 的行数据变更
     */
    private boolean isShowRowChange(CanalEntry.Entry entry) {
        if (entry == null || entry.getEntryType() != CanalEntry.EntryType.ROWDATA) {
            return false;
        }
        CanalEntry.Header header = entry.getHeader();
        return header != null && SHOW_TABLE.equalsIgnoreCase(header.getTableName());
    }

    /**
     * 从行变更中提取主键 ID，覆盖新增、更新、删除三类事件
     */
    private void collectChangedShowIds(CanalEntry.RowChange rowChange, Set<Long> showIds) {
        CanalEntry.EventType eventType = rowChange.getEventType();
        if (eventType != CanalEntry.EventType.INSERT
                && eventType != CanalEntry.EventType.UPDATE
                && eventType != CanalEntry.EventType.DELETE) {
            return;
        }
        for (CanalEntry.RowData rowData : rowChange.getRowDatasList()) {
            List<CanalEntry.Column> columns = eventType == CanalEntry.EventType.DELETE
                    ? rowData.getBeforeColumnsList()
                    : rowData.getAfterColumnsList();
            Long showId = extractId(columns);
            if (showId != null) {
                showIds.add(showId);
            }
        }
    }

    /**
     * 从列集合中提取 id 列
     */
    private Long extractId(List<CanalEntry.Column> columns) {
        if (columns == null || columns.isEmpty()) {
            return null;
        }
        for (CanalEntry.Column column : columns) {
            if (ID_COLUMN.equalsIgnoreCase(column.getName())) {
                String value = column.getValue();
                if (StrUtil.isBlank(value)) {
                    return null;
                }
                try {
                    return Long.parseLong(value.trim());
                } catch (NumberFormatException e) {
                    log.warn("[Canal] tb_show 主键解析失败，value:{}", value);
                    return null;
                }
            }
        }
        return null;
    }

    private void disconnectQuietly() {
        CanalConnector current = connector;
        connector = null;
        if (current != null) {
            try {
                current.disconnect();
            } catch (Exception e) {
                log.debug("[Canal] 断开连接异常:{}", e.getMessage());
            }
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
