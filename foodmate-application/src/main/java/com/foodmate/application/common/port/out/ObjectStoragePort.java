package com.foodmate.application.common.port.out;

import java.io.InputStream;
import java.time.Duration;

/** 应用层拥有的对象存储端口，供多个业务模块复用。 */
public interface ObjectStoragePort {
    void ensureBucket(String bucket);

    void put(String bucket, String key, InputStream input, long size, String contentType);

    /** 读取受授权的对象内容；调用方必须先校验对象 key 属于业务命名空间。 */
    byte[] read(String bucket, String key);

    void delete(String bucket, String key);

    /** 返回清理操作后对象是否仍然存在。 */
    boolean exists(String bucket, String key);

    String presignedGet(String bucket, String key, Duration expiry);
}
