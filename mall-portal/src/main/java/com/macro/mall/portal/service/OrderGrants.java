package com.macro.mall.portal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.macro.mall.portal.util.StpMemberUtil;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;

@Service
public class OrderGrants {
    @org.springframework.beans.factory.annotation.Value("${nova.cancellation.enabled:false}")
    private boolean cancellation;

    @org.springframework.beans.factory.annotation.Value("${nova.returns.enabled:false}")
    private boolean returns;

    public static final String CREATE = "return:create:self", STATUS = "return:read:self";

    public static final String CANCEL = "order:cancel:self";
    public static final String READ = "order:read:self", TRACK = "logistics:read:self";
    private static final String PREFIX = "nova:order:v1:";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public OrderGrants(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public record Grant(
            long owner,
            String loginHash,
            String session,
            String epoch,
            Set<String> scopes,
            long expires) {}

    public record Access(Grant grant, String scope, String task) {}

    public record Reference(
            long owner, String epoch, String session, String task, String batch, long order) {}

    public static class Rejected extends RuntimeException {
        public final int code;

        public Rejected(int code) {
            this.code = code;
        }
    }

    public static String random() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public static String valid(String id) {
        if (id == null || !id.matches("[a-f0-9]{64}")) throw new Rejected(403);
        return id;
    }

    private static String hash(String id) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(id.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException();
        }
    }

    private String save(String kind, Object data, long ttl) {
        if (ttl <= 0) throw new Rejected(401);
        String id = random();
        try {
            redis.opsForValue()
                    .set(
                            PREFIX + kind + hash(id),
                            mapper.writeValueAsString(data),
                            Duration.ofMillis(ttl));
        } catch (java.io.IOException e) {
            throw new Rejected(503);
        }
        return id;
    }

    private <T> T load(String kind, String id, Class<T> type) {
        String key = PREFIX + kind + hash(valid(id));
        String data =
                kind.equals("ticket")
                        ? redis.opsForValue().getAndDelete(key)
                        : redis.opsForValue().get(key);
        if (data == null)
            throw new Rejected((kind.equals("ref") || kind.equals("line")) ? 410 : 401);
        try {
            return mapper.readValue(data, type);
        } catch (java.io.IOException e) {
            throw new Rejected(503);
        }
    }

    public String issue(String session, Set<String> scopes) {
        Set<String> enabled = new HashSet<>(Set.of(READ, TRACK));
        if (cancellation) enabled.add(CANCEL);
        if (returns) enabled.addAll(Set.of(CREATE, STATUS));
        if (scopes == null
                || scopes.isEmpty()
                || !enabled.containsAll(scopes)
                || (scopes.contains(CANCEL) || scopes.contains(CREATE)) && !scopes.contains(READ))
            throw new Rejected(403);
        long owner = StpMemberUtil.getLoginIdAsLong();
        String login = hash(StpMemberUtil.getTokenValue());
        String key = PREFIX + "session" + valid(session);
        // The same login may renew its grant without reordering or losing its display batch.
        String identity = hash(owner + ":" + login);
        var rotate =
                new org.springframework.data.redis.core.script.DefaultRedisScript<String>(
                        """
                        local old=redis.call('GET',KEYS[1])
                        if not old or string.sub(old,1,64)~=ARGV[1] then old=ARGV[1]..ARGV[2] end
                        redis.call('SET',KEYS[1],old,'EX',2100)
                        return old
                        """,
                        String.class);
        String epoch = redis.execute(rotate, List.of(key), identity, random());
        if (epoch == null) throw new Rejected(503);
        long remaining = StpMemberUtil.getTokenTimeout();
        if (remaining != -1 && remaining <= 0) throw new Rejected(401);
        long ttl = remaining == -1 ? 300000 : Math.min(300, remaining) * 1000;
        var grant =
                new Grant(owner, login, session, epoch, scopes, System.currentTimeMillis() + ttl);
        return save("ticket", grant, Math.min(30000, ttl));
    }

    private void check(Grant g, String session) {
        if (!g.session.equals(valid(session))) throw new Rejected(403);
        if (g.expires <= System.currentTimeMillis()
                || !g.epoch.equals(redis.opsForValue().get(PREFIX + "session" + session)))
            throw new Rejected(401);
        boolean active =
                StpMemberUtil.getTokenValueListByLoginId(g.owner).stream()
                        .anyMatch(
                                t ->
                                        hash(t).equals(g.loginHash)
                                                && Long.toString(g.owner)
                                                        .equals(
                                                                String.valueOf(
                                                                        StpMemberUtil
                                                                                .getLoginIdByToken(
                                                                                        t))));
        if (!active) throw new Rejected(401);
    }

    public Map<String, Object> exchange(String ticket, String session) {
        var g = load("ticket", ticket, Grant.class);
        check(g, session);
        return Map.of(
                "grant",
                save("grant", g, g.expires - System.currentTimeMillis()),
                "subject",
                Long.toString(g.owner),
                "scopes",
                g.scopes,
                "expires",
                g.expires);
    }

    public Map<String, Object> access(String id, String session, String task, String scope) {
        var g = load("grant", id, Grant.class);
        check(g, session);
        if (!g.scopes.contains(scope)) throw new Rejected(403);
        var a = new Access(g, scope, valid(task));
        long ttl = Math.min(60000, g.expires - System.currentTimeMillis());
        return Map.of(
                "access",
                save("access", a, ttl),
                "subject",
                Long.toString(g.owner),
                "session",
                g.session,
                "scope",
                scope,
                "expires",
                g.expires);
    }

    public Access verify(String access, String scope) {
        var a = load("access", access, Access.class);
        if (!scope.equals(a.scope)) throw new Rejected(403);
        check(a.grant, a.grant.session);
        return a;
    }

    public String reference(Access a, String batch, long order) {
        var g = a.grant;
        return save(
                "ref", new Reference(g.owner, g.epoch, g.session, a.task, batch, order), 1800000);
    }

    public long resolve(Access a, String id) {
        var r = load("ref", id, Reference.class);
        var g = a.grant;
        if (r.owner != g.owner
                || !r.epoch.equals(g.epoch)
                || !r.session.equals(g.session)
                || !r.task.equals(a.task)) throw new Rejected(404);
        return r.order;
    }

    public record Line(
            long owner,
            String epoch,
            String session,
            String task,
            String batch,
            long order,
            long item,
            long sku,
            long expires) {}

    public String line(Access a, String batch, long order, long item, long sku) {
        var g = a.grant;
        return save(
                "line",
                new Line(
                        g.owner,
                        g.epoch,
                        g.session,
                        a.task,
                        batch,
                        order,
                        item,
                        sku,
                        System.currentTimeMillis() + 1800000),
                1800000);
    }

    public Line resolveLine(Access a, String ref) {
        var l = load("line", ref, Line.class);
        var g = a.grant;
        if (l.owner != g.owner
                || !l.epoch.equals(g.epoch)
                || !l.session.equals(g.session)
                || !l.task.equals(a.task)) throw new Rejected(404);
        return l;
    }

    public Line memberLine(String ref) {
        var l = load("line", ref, Line.class);
        if (l.owner != StpMemberUtil.getLoginIdAsLong()
                || !l.epoch.startsWith(hash(l.owner + ":" + hash(StpMemberUtil.getTokenValue())))
                || !l.epoch.equals(redis.opsForValue().get(PREFIX + "session" + l.session)))
            throw new Rejected(404);
        return l;
    }
}
