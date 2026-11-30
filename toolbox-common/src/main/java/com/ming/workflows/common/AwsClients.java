package com.ming.workflows.common;

import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * The AWS clients a step uses. Region {@code eu-central-1}, the JDK's URL connection as HTTP client, and the default
 * credentials chain (Pod Identity in the cluster, the AWS profile on a laptop). Retries and timeouts are the SDK's
 * defaults; nothing here changes them.
 */
public record AwsClients(SsmClient ssm, Ec2Client ec2, S3Client s3, ElasticLoadBalancingV2Client elb,
                         CloudWatchClient cloudWatch, StsClient sts) {

    public static final Region REGION = Region.EU_CENTRAL_1;

    public static AwsClients create() {
        return new AwsClients(build(SsmClient.builder()), build(Ec2Client.builder()), build(S3Client.builder()),
                build(ElasticLoadBalancingV2Client.builder()), build(CloudWatchClient.builder()),
                build(StsClient.builder()));
    }

    /** Every client the same way: the region and the HTTP client. */
    private static <BuilderT extends AwsClientBuilder<BuilderT, ClientT> & AwsSyncClientBuilder<BuilderT, ClientT>,
            ClientT> ClientT build(BuilderT builder) {
        return builder.region(REGION).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
    }
}
