package com.macro.mall.portal.service;

import com.macro.mall.portal.service.OrderGrants.Rejected;

import io.minio.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.util.*;

@Service
public class ReturnProofs {
    final JdbcTemplate db;
    final MinioClient client;
    final String bucket;

    @Value("${nova.returns.enabled:false}")
    boolean enabled;

    public ReturnProofs(
            JdbcTemplate db,
            @Value("${NOVA_PROOF_ENDPOINT:}") String url,
            @Value("${NOVA_PROOF_ACCESS:}") String user,
            @Value("${NOVA_PROOF_SECRET:}") String password,
            @Value("${NOVA_PROOF_BUCKET:nova-private-returns}") String bucket) {
        this.db = db;
        this.bucket = bucket;
        client =
                url.isBlank()
                        ? null
                        : MinioClient.builder().endpoint(url).credentials(user, password).build();
    }

    public String store(List<MultipartFile> files) {
        if (files == null || files.isEmpty()) return "";
        if (files.size() > 3) throw new Rejected(400);
        if (client == null) throw new Rejected(503);
        var keys = new ArrayList<String>();
        try {
            for (var file : files) {
                if (file.isEmpty()
                        || file.getSize() > 2097152
                        || !Set.of("image/jpeg", "image/png")
                                .contains(Objects.toString(file.getContentType(), "")))
                    throw new Rejected(400);
                byte[] bytes;
                try (var input =
                        javax.imageio.ImageIO.createImageInputStream(file.getInputStream())) {
                    var list = javax.imageio.ImageIO.getImageReaders(input);
                    if (!list.hasNext()) throw new Rejected(400);
                    var reader = list.next();
                    try {
                        reader.setInput(input);
                        String fmt = reader.getFormatName().toLowerCase(Locale.ROOT);
                        if (!("image/" + fmt).equals(file.getContentType())
                                || (long) reader.getWidth(0) * reader.getHeight(0) > 12000000)
                            throw new Rejected(400);
                        var out = new ByteArrayOutputStream();
                        if (!javax.imageio.ImageIO.write(reader.read(0), fmt, out)
                                || out.size() > 2097152) throw new Rejected(400);
                        bytes = out.toByteArray();
                    } finally {
                        reader.dispose();
                    }
                }
                String key = "returns/" + OrderGrants.random();
                keys.add(key);
                client.putObject(
                        PutObjectArgs.builder().bucket(bucket).object(key).stream(
                                        new ByteArrayInputStream(bytes), bytes.length, -1)
                                .contentType(file.getContentType())
                                .build());
            }
            return String.join(",", keys);
        } catch (Exception ex) {
            remove(String.join(",", keys));
            throw new Rejected(ex instanceof Rejected ? 400 : 503);
        }
    }

    public boolean remove(String keys) {
        if (keys.isBlank()) return true;
        try {
            for (String key : keys.split(","))
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    @Scheduled(fixedDelay = 60000)
    @org.springframework.transaction.annotation.Transactional
    public void cleanup() {
        if (!enabled) return;
        for (var row :
                db.queryForList(
                        "select ref,objects from oms_return_apply_draft where expires_at<now() and"
                            + " consumed_at is null limit 50 for update")) {
            if (remove(row.get("objects").toString()))
                db.update(
                        "delete from oms_return_apply_draft where ref=? and consumed_at is null",
                        row.get("ref"));
        }
        db.update(
                "delete from oms_return_apply_draft where consumed_at is not null and"
                    + " expires_at<now() limit 50");
    }
}
