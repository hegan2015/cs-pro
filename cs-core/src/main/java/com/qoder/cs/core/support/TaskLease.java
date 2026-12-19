package com.qoder.cs.core.support;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 定时任务跨实例租约（DB 行级）：INSERT 抢占或接管已过期租约。
 * 未抢到的实例直接跳过本轮，避免多实例重复全量聚合/回查。
 * 任务本身仍须幂等（租约过期后可能被另一实例接管）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskLease {

    private final TaskLockMapper mapper;
    private final String owner = UUID.randomUUID().toString();

    public boolean tryAcquire(String name, long ttlMs) {
        long now = System.currentTimeMillis();
        long expireAt = now + ttlMs;
        try {
            return mapper.insert(name, owner, expireAt) == 1;
        } catch (DuplicateKeyException e) {
            return mapper.takeover(name, owner, expireAt, now) == 1;
        }
    }

    public void release(String name) {
        try {
            mapper.release(name, owner);
        } catch (Exception e) {
            log.debug("任务租约释放失败 name={}: {}", name, e.getMessage());
        }
    }
}
