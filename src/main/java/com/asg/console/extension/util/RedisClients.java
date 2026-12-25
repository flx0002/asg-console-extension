package com.asg.console.extension.util;

import redis.clients.jedis.Jedis;

public final class RedisClients {
    private RedisClients() {}

    public static Jedis open(String host, int port) {
        Jedis jedis = new Jedis(host, port);
        String password = System.getenv("ASG_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) {
            jedis.auth(password);
        }
        return jedis;
    }
}
