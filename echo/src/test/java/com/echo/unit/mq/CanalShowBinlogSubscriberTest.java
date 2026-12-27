package com.echo.unit.mq;

import com.alibaba.otter.canal.protocol.CanalEntry;
import com.echo.component.ShowCacheInvalidator;
import com.echo.mq.CanalShowBinlogSubscriber;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CanalShowBinlogSubscriber 单元测试：验证 binlog 解析与演出缓存失效触发
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CanalShowBinlogSubscriber - binlog 订阅解析")
class CanalShowBinlogSubscriberTest {

    @Mock
    private ShowCacheInvalidator showCacheInvalidator;

    private CanalShowBinlogSubscriber subscriber;

    @BeforeEach
    void setUp() {
        subscriber = new CanalShowBinlogSubscriber();
        ReflectionTestUtils.setField(subscriber, "showCacheInvalidator", showCacheInvalidator);
    }

    @Test
    @DisplayName("tb_show 更新事件：提取主键并去重触发缓存失效")
    void handleUpdateEntriesDeduplicatesShowIds() {
        CanalEntry.Entry update1 = rowEntry("tb_show", CanalEntry.EventType.UPDATE,
                rowDataWithAfterId("1001"));
        CanalEntry.Entry update2 = rowEntry("tb_show", CanalEntry.EventType.UPDATE,
                rowDataWithAfterId("1001"));
        CanalEntry.Entry insert = rowEntry("tb_show", CanalEntry.EventType.INSERT,
                rowDataWithAfterId("1002"));

        Set<Long> showIds = subscriber.handleEntries(Arrays.asList(update1, update2, insert));

        assertEquals(Set.of(1001L, 1002L), showIds);
        verify(showCacheInvalidator).invalidateNow(1001L);
        verify(showCacheInvalidator).invalidateNow(1002L);
    }

    @Test
    @DisplayName("tb_show 删除事件：从 beforeColumns 提取主键")
    void handleDeleteEntryUsesBeforeColumns() {
        CanalEntry.RowData rowData = CanalEntry.RowData.newBuilder()
                .addBeforeColumns(column("id", "2001"))
                .build();
        CanalEntry.Entry deleteEntry = rowEntry("tb_show", CanalEntry.EventType.DELETE, rowData);

        Set<Long> showIds = subscriber.handleEntries(Collections.singletonList(deleteEntry));

        assertEquals(Set.of(2001L), showIds);
        verify(showCacheInvalidator).invalidateNow(2001L);
    }

    @Test
    @DisplayName("其他表、DDL 与事务边界条目：保持静默")
    void ignoreOtherTablesDdlAndTransactionEntries() {
        CanalEntry.Entry otherTable = rowEntry("tb_ticket", CanalEntry.EventType.UPDATE,
                rowDataWithAfterId("3001"));
        CanalEntry.RowChange ddl = CanalEntry.RowChange.newBuilder()
                .setEventType(CanalEntry.EventType.ALTER)
                .setIsDdl(true)
                .build();
        CanalEntry.Entry ddlEntry = CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder().setTableName("tb_show").build())
                .setStoreValue(ddl.toByteString())
                .build();
        CanalEntry.Entry transactionEnd = CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.TRANSACTIONEND)
                .setHeader(CanalEntry.Header.newBuilder().setTableName("tb_show").build())
                .build();

        Set<Long> showIds = subscriber.handleEntries(List.of(otherTable, ddlEntry, transactionEnd));

        assertTrue(showIds.isEmpty());
        verify(showCacheInvalidator, never()).invalidateNow(anyLong());
    }

    @Test
    @DisplayName("缺少 id 列或主键非法：跳过该行并继续处理后续行")
    void skipInvalidRowsAndContinue() {
        CanalEntry.RowData noIdRow = CanalEntry.RowData.newBuilder()
                .addAfterColumns(column("name", "演出"))
                .build();
        CanalEntry.RowData badIdRow = CanalEntry.RowData.newBuilder()
                .addAfterColumns(column("id", "abc"))
                .build();
        CanalEntry.RowData validRow = rowDataWithAfterId("4001");

        CanalEntry.Entry entry = rowEntry("tb_show", CanalEntry.EventType.UPDATE, noIdRow, badIdRow, validRow);

        Set<Long> showIds = subscriber.handleEntries(Collections.singletonList(entry));

        assertEquals(Set.of(4001L), showIds);
        verify(showCacheInvalidator, times(1)).invalidateNow(4001L);
    }

    private CanalEntry.Entry rowEntry(String table, CanalEntry.EventType eventType,
                                      CanalEntry.RowData... rowDatas) {
        CanalEntry.RowChange.Builder rowChange = CanalEntry.RowChange.newBuilder()
                .setEventType(eventType);
        for (CanalEntry.RowData rowData : rowDatas) {
            rowChange.addRowDatas(rowData);
        }
        return CanalEntry.Entry.newBuilder()
                .setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder()
                        .setSchemaName("echo")
                        .setTableName(table)
                        .build())
                .setStoreValue(rowChange.build().toByteString())
                .build();
    }

    private CanalEntry.RowData rowDataWithAfterId(String id) {
        return CanalEntry.RowData.newBuilder()
                .addAfterColumns(column("id", id))
                .build();
    }

    private CanalEntry.Column column(String name, String value) {
        return CanalEntry.Column.newBuilder()
                .setName(name)
                .setValue(value)
                .build();
    }
}
