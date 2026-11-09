package com.foodmate.infrastructure.storage;

import com.foodmate.application.common.port.out.ObjectStoragePort;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.InsufficientDataException;
import io.minio.errors.InternalException;
import io.minio.errors.InvalidResponseException;
import io.minio.errors.ServerException;
import io.minio.errors.XmlParserException;
import io.minio.http.Method;
import java.io.IOException;
import java.io.InputStream;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** 应用层对象存储端口的 MinIO 实现。 */
@Component
public final class MinioObjectStorageAdapter implements ObjectStoragePort {
    private final MinioClient client;

    public MinioObjectStorageAdapter(MinioClient client) {
        this.client = client;
    }

    @Override
    public void ensureBucket(String bucket) {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (ErrorResponseException
                | InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to ensure object storage bucket", exception);
        }
    }

    @Override
    public void put(String bucket, String key, InputStream input, long size, String contentType) {
        try {
            client.putObject(
                    PutObjectArgs.builder().bucket(bucket).object(key).stream(input, size, -1)
                            .contentType(contentType)
                            .build());
        } catch (ErrorResponseException
                | InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to put object " + key, exception);
        }
    }

    @Override
    public byte[] read(String bucket, String key) {
        try (InputStream input =
                client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            return input.readAllBytes();
        } catch (ErrorResponseException
                | InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to read object " + key, exception);
        }
    }

    @Override
    public void delete(String bucket, String key) {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (ErrorResponseException
                | InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to delete object " + key, exception);
        }
    }

    @Override
    public boolean exists(String bucket, String key) {
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            return true;
        } catch (ErrorResponseException exception) {
            String code = exception.errorResponse().code();
            if ("NoSuchKey".equals(code)
                    || "NoSuchObject".equals(code)
                    || "NotFound".equals(code)) {
                return false;
            }
            throw storageFailure("unable to verify object existence", exception);
        } catch (InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to verify object existence", exception);
        }
    }

    @Override
    public String presignedGet(String bucket, String key, Duration expiry) {
        try {
            return client.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(bucket)
                            .object(key)
                            .expiry(Math.toIntExact(expiry.toSeconds()))
                            .build());
        } catch (ErrorResponseException
                | InsufficientDataException
                | InternalException
                | InvalidKeyException
                | InvalidResponseException
                | IOException
                | NoSuchAlgorithmException
                | ServerException
                | XmlParserException
                | RuntimeException exception) {
            throw storageFailure("unable to create object download URL", exception);
        }
    }

    private IllegalStateException storageFailure(String message, Exception cause) {
        return new IllegalStateException(message, cause);
    }
}
