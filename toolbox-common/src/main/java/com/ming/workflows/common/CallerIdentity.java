package com.ming.workflows.common;

import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

/**
 * Who the step runs as: one {@code GetCallerIdentity} call, on first use, shared by everything in the process that
 * needs the ARN or the account. A step is one short process, so the identity can't change under it.
 */
public final class CallerIdentity {

    private final StsClient sts;
    private GetCallerIdentityResponse identity;

    public CallerIdentity(StsClient sts) {
        this.sts = sts;
    }

    public String arn() {
        return identity().arn();
    }

    public String account() {
        return identity().account();
    }

    private GetCallerIdentityResponse identity() {
        if (identity == null) {
            identity = sts.getCallerIdentity(GetCallerIdentityRequest.builder().build());
        }
        return identity;
    }
}
