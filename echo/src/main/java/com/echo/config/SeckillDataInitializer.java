package com.echo.config;

import com.echo.entity.SeckillTicket;
import com.echo.service.ISeckillTicketService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.List;

/**
 * 启动时的秒杀缓存初始化：逐个委托 {@link ISeckillTicketService#preloadSeckillStock(Long)}
 * 从MySQL快照建立库存Key与已购集合Key，重建口径与周期守卫保持一致。
 */
@Slf4j
@Component
public class SeckillDataInitializer implements CommandLineRunner {

    @Value("${seckill.init-on-startup:true}")
    private boolean initOnStartup;

    @Resource
    private ISeckillTicketService seckillTicketService;

    @Override
    public void run(String... args) {
        if (!initOnStartup) {
            log.info("[秒杀数据初始化] 已禁用，跳过（可通过 seckill.init-on-startup=true 启用）");
            return;
        }

        log.info("[秒杀数据初始化] 开始同步Redis秒杀数据...");
        try {
            List<SeckillTicket> seckillTickets = seckillTicketService.list();
            if (seckillTickets.isEmpty()) {
                log.info("[秒杀数据初始化] 无秒杀票档数据，跳过");
                return;
            }

            int handledCount = 0;
            for (SeckillTicket st : seckillTickets) {
                if (st.getTicketId() != null && st.getStock() != null && st.getStock() > 0) {
                    seckillTicketService.preloadSeckillStock(st.getTicketId());
                    handledCount++;
                }
            }
            log.info("[秒杀数据初始化] 同步完成 - 已处理:{}, 总计:{}", handledCount, seckillTickets.size());

        } catch (Exception e) {
            log.error("[秒杀数据初始化] 同步异常", e);
        }
    }
}
