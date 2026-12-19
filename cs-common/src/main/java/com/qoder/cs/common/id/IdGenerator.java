package com.qoder.cs.common.id;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 跨方言取号器：H2 走原生 SEQUENCE（NEXT VALUE FOR），MySQL 走号表
 * cs_sequence + LAST_INSERT_ID(expr) 原子取号（同一连接内 UPDATE→SELECT，多实例安全）。
 * seq 名白名单校验，杜绝拼接注入。
 * 号段缓存：每次向库申请一段（默认 100 个），进程内递增分配；进程重启/崩溃只产生空洞，不影响唯一性。
 */
public class IdGenerator {

    private static final Set<String> ALLOWED = Set.of(
            "seq_session", "seq_message", "seq_ticket", "seq_note", "seq_kb",
            "seq_llm_call", "seq_tenant", "seq_sub_order", "seq_invoice", "seq_memory");

    private static final int DEFAULT_STEP = 100;

    private final DataSource ds;
    private final boolean mysql;
    private final int step;
    private final Map<String, Segment> segments = new ConcurrentHashMap<>();

    private static final class Segment {
        private long next = 1;
        private long end = 0;
    }

    public IdGenerator(DataSource ds, boolean mysql) {
        this(ds, mysql, DEFAULT_STEP);
    }

    public IdGenerator(DataSource ds, boolean mysql, int step) {
        this.ds = ds;
        this.mysql = mysql;
        this.step = Math.max(1, step);
    }

    public long next(String seq) {
        if (!ALLOWED.contains(seq)) {
            throw new IllegalArgumentException("unknown sequence: " + seq);
        }
        Segment seg = segments.computeIfAbsent(seq, k -> new Segment());
        synchronized (seg) {
            if (seg.next > seg.end) {
                long[] block = allocate(seq);
                seg.next = block[0];
                seg.end = block[1];
            }
            return seg.next++;
        }
    }

    /** 申请一个号段，返回 [起始值, 结束值]。 */
    private long[] allocate(String seq) {
        if (mysql) {
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                int updated = s.executeUpdate("UPDATE cs_sequence SET next_val = LAST_INSERT_ID(next_val + " + step + ")"
                        + " WHERE name = '" + seq.substring("seq_".length()) + "'");
                if (updated != 1) {
                    throw new IllegalStateException("sequence row missing: " + seq);
                }
                try (ResultSet r = s.executeQuery("SELECT LAST_INSERT_ID()")) {
                    if (r.next()) {
                        long end = r.getLong(1);
                        return new long[]{end - step + 1, end};
                    }
                }
                throw new IllegalStateException("LAST_INSERT_ID unavailable for " + seq);
            } catch (SQLException e) {
                throw new IllegalStateException("取号失败 " + seq, e);
            }
        }
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            long start = -1;
            long end = -1;
            try (ResultSet r = s.executeQuery("SELECT NEXT VALUE FOR " + seq
                    + " FROM SYSTEM_RANGE(1, " + step + ")")) {
                while (r.next()) {
                    long v = r.getLong(1);
                    if (start < 0) {
                        start = v;
                    }
                    end = v;
                }
            } catch (SQLException batchUnsupported) {
                start = -1;
                end = -1;
            }
            if (start < 0) {
                // 方言不支持带 FROM 的批量取号：同一连接内逐次取值
                try (Statement s2 = c.createStatement()) {
                    for (int i = 0; i < step; i++) {
                        try (ResultSet r = s2.executeQuery("SELECT NEXT VALUE FOR " + seq)) {
                            if (r.next()) {
                                long v = r.getLong(1);
                                if (start < 0) {
                                    start = v;
                                }
                                end = v;
                            }
                        }
                    }
                }
            }
            if (start < 0) {
                throw new IllegalStateException("sequence missing: " + seq);
            }
            return new long[]{start, end};
        } catch (SQLException e) {
            throw new IllegalStateException("取号失败 " + seq, e);
        }
    }
}
