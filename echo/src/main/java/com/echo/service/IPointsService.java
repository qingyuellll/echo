package com.echo.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.echo.dto.Result;
import com.echo.entity.PointsRecord;

/**
 * 积分服务接口
 *
 * @author tulip
 */
public interface IPointsService extends IService<PointsRecord> {

    Result<?> addPoints(Long userId, Integer points, Integer type, String description, Long relatedId);

    /**
     * 扣回积分（余额不足时按实际可扣金额扣到 0 为止），流水记录实际扣回数量
     */
    Result<?> deductPoints(Long userId, Integer points, Integer type, String description, Long relatedId);

    Result<?> exchangeCoupon();

    Result<?> lottery();

    Result<?> queryMyPoints();

    Result<?> queryMyPointsRecords(Integer current);

    Result<?> queryLotteryRecords(Integer current);
}
