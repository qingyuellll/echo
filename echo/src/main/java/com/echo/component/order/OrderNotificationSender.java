package com.echo.component.order;

import com.echo.enums.NotificationType;
import com.echo.message.NotificationMessage;
import com.echo.utils.MqConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendCallback;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 订单通知异步发送器：统一封装 RocketMQ 异步发送与异常隔离，发送失败不影响主流程。
 *
 * @author echo
 */
@Slf4j
@Component
public class OrderNotificationSender {

    @Resource
    private RocketMQTemplate rocketMQTemplate;

    public void send(Long userId, NotificationType type, String title, String content, Long relatedId) {
        try {
            NotificationMessage msg = NotificationMessage.of(userId, type, title, content, relatedId);
            rocketMQTemplate.asyncSend(MqConstants.NOTIFICATION_TOPIC,
                    MessageBuilder.withPayload(msg).build(),
                    new SendCallback() {
                        @Override
                        public void onSuccess(SendResult sendResult) {
                            log.debug("[通知] 通知消息已发送，userId:{}, type:{}", userId, type);
                        }

                        @Override
                        public void onException(Throwable e) {
                            log.warn("[通知] 通知消息发送失败（不影响核心功能），userId:{}, type:{}, error:{}", userId, type, e.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("[通知] 发送通知异常（不影响核心功能），userId:{}, error:{}", userId, e.getMessage());
        }
    }
}
