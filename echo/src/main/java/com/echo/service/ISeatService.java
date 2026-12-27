package com.echo.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.echo.dto.Result;
import com.echo.dto.SeatBatchCreateDTO;
import com.echo.entity.Seat;

/**
 * 座位服务接口
 *
 * @author tulip
 */
public interface ISeatService extends IService<Seat> {
    Result<?> querySeatsByTicket(Long ticketId);
    Result<?> lockSeat(Long ticketId, Long seatId);
    Result<?> releaseSeat(Long ticketId, Long seatId);

    /**
     * 按座位归属用户原子释放座位锁，锁值不属于该用户时保持现状
     *
     * @param ticketId 票种ID
     * @param seatId   座位ID
     * @param userId   归属用户ID
     * @return true=本次调用删除了该用户的座位锁
     */
    boolean releaseSeatLockIfOwned(Long ticketId, Long seatId, Long userId);

    Result<?> batchCreateSeats(Long ticketId, SeatBatchCreateDTO dto);
}
