package com.ming.workflows.loadrun;

import java.util.Optional;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

/**
 * The cluster's shared ALB, the one the AWS Load Balancer Controller creates for the Gateway {@code edge/shared}. Its
 * name is generated, so it is found by prefix. Preflight reads its DNS name (the default base URL), collect its
 * CloudWatch dimension.
 */
public final class SharedAlb {

    /** The controller names the ALB {@code k8s-<namespace>-<gateway>-<hash>}. */
    public static final String NAME_PREFIX = "k8s-edge-shared";

    /** CloudWatch's {@code LoadBalancer} dimension is the ARN after this. */
    private static final String ARN_MARKER = "loadbalancer/";

    private final ElasticLoadBalancingV2Client elb;

    public SharedAlb(ElasticLoadBalancingV2Client elb) {
        this.elb = elb;
    }

    /** The first ALB whose name starts with {@link #NAME_PREFIX}, paging until found; empty when none exists. */
    public Optional<LoadBalancer> find() {
        String marker = null;
        do {
            DescribeLoadBalancersResponse response = elb.describeLoadBalancers(
                    DescribeLoadBalancersRequest.builder().marker(marker).build());
            Optional<LoadBalancer> shared = response.loadBalancers().stream()
                    .filter(loadBalancer -> loadBalancer.loadBalancerName() != null
                            && loadBalancer.loadBalancerName().startsWith(NAME_PREFIX))
                    .findFirst();
            if (shared.isPresent()) {
                return shared;
            }
            marker = response.nextMarker();
        } while (marker != null && !marker.isEmpty());
        return Optional.empty();
    }

    /** The load balancer's DNS name, "" when AWS reports none. */
    public static String dnsName(LoadBalancer loadBalancer) {
        return loadBalancer.dnsName() == null ? "" : loadBalancer.dnsName();
    }

    /** The CloudWatch {@code LoadBalancer} dimension: the ARN after {@code loadbalancer/}, or the whole ARN. */
    public static String cloudWatchDimension(LoadBalancer loadBalancer) {
        String arn = loadBalancer.loadBalancerArn();
        int markerIndex = arn.indexOf(ARN_MARKER);
        return markerIndex < 0 ? arn : arn.substring(markerIndex + ARN_MARKER.length());
    }
}
