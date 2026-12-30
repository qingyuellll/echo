package com.echo.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.echo.entity.SeckillTicket;

/**
 * 秒杀票服务接口
 *
 * @author tulip
 */
public interface ISeckillTicketService extends IService<SeckillTicket> {

    /**
     * 预热单个秒杀票的Redis库存与已购集合（动态TTL）。
     * 两个Key均存在时只续期TTL；任一Key缺失时从MySQL快照经重建Lua原子恢复：
     * 库存 = 票种剩余库存 - 在途预订单占用，已购集合 = 有效订单用户 + 在途预订单用户。
     * 调用方：启动初始化(SeckillDataInitializer)、周期守卫(SeckillStockGuard)。
     * 秒杀入口在活动期间保持对MySQL零访问，回源预热统一收敛到本方法。
     *
     * @param ticketId 票种ID
     */
    void preloadSeckillStock(Long ticketId);
}
