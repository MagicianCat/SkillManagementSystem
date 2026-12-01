package com.company.skillplatform.storage.infrastructure;

import com.qcloud.cos.exception.CosServiceException;
import io.minio.errors.ErrorResponseException;

final class StorageFailure extends RuntimeException {
    StorageFailure(String code) {
        super(code);
    }

    static StorageFailure from(String code, Exception error) {
        if (error instanceof StorageFailure failure) {
            return failure;
        }
        if (error instanceof CosServiceException cos) {
            return new StorageFailure(code + " status=" + cos.getStatusCode() + " providerCode="
                    + safe(cos.getErrorCode()) + " requestId=" + safe(cos.getRequestId()));
        }
        if (error instanceof ErrorResponseException minio) {
            return new StorageFailure(code + " providerCode=" + safe(minio.errorResponse().code())
                    + " requestId=" + safe(minio.errorResponse().requestId()));
        }
        return new StorageFailure(code + " type=" + error.getClass().getSimpleName());
    }

    private static String safe(String value) {
        return value != null && value.matches("[A-Za-z0-9_=-]{1,128}") ? value : "-";
    }
}
