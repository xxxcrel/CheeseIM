package com.cheeseocean.im.infra.state.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;

/**
 * 启用 Lettuce 连接池时关闭 {@code shareNativeConnection}，避免普通命令继续复用单条原生 TCP 连接造成队头阻塞。
 *
 * @author xxxcrel
 */
public class LettuceShareNativeConnectionPostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof LettuceConnectionFactory factory
                && factory.getClientConfiguration() instanceof LettucePoolingClientConfiguration) {
            factory.setShareNativeConnection(false);
        }
        return bean;
    }
}
