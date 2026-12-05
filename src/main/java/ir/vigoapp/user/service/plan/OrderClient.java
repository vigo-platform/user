package ir.vigoapp.user.service.plan;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import ir.vigoapp.contracts.order.v1.CreatePlanOrderRequest;
import ir.vigoapp.contracts.order.v1.OrderServiceGrpc;
import ir.vigoapp.contracts.order.v1.CreatePlanOrderResponse;
import ir.vigoapp.contracts.order.v1.PlanQuote;
import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.entity.plan.subscription.PlanPurchase;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLException;
import java.io.File;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
public class OrderClient {
    private final ManagedChannel channel;
    private final OrderServiceGrpc.OrderServiceBlockingStub orders;
    private final long timeoutMillis;

    public OrderClient(@Value("${app.order-grpc.host:}") String host,
                       @Value("${app.order-grpc.port:50052}") int port,
                       @Value("${app.order-grpc.timeout-ms:3000}") long timeoutMillis,
                       @Value("${app.order-grpc.dev-plaintext-enabled:false}") boolean plaintext,
                       @Value("${app.order-grpc.certificate:}") String certificate,
                       @Value("${app.order-grpc.private-key:}") String privateKey,
                       @Value("${app.order-grpc.trust-certificate:}") String trustCertificate,
                       Environment environment) {
        this.timeoutMillis = timeoutMillis;
        if (plaintext && !List.of(environment.getActiveProfiles()).equals(List.of("dev"))) {
            throw new IllegalStateException("Plaintext Order gRPC requires the dev profile alone");
        }
        if (host.isBlank()) {
            channel = null;
            orders = null;
            return;
        }
        if (port < 1 || port > 65535 || timeoutMillis < 1) {
            throw new IllegalArgumentException("Invalid Order gRPC port or timeout");
        }
        var builder = NettyChannelBuilder.forAddress(host, port)
                .maxInboundMessageSize(64 * 1024).disableRetry();
        if (plaintext) {
            builder.usePlaintext();
        } else {
            try {
                // Netty verifies the Order certificate against the configured host.
                builder.sslContext(GrpcSslContexts.forClient()
                        .trustManager(tlsFile(trustCertificate))
                        .keyManager(tlsFile(certificate), tlsFile(privateKey))
                        .build());
            } catch (SSLException e) {
                throw new IllegalStateException("Invalid Order gRPC mutual TLS configuration", e);
            }
        }
        channel = builder.build();
        orders = OrderServiceGrpc.newBlockingStub(channel);
    }

    private static File tlsFile(String path) {
        var file = new File(path);
        if (path.isBlank() || !file.isFile() || !file.canRead()) {
            throw new IllegalStateException("Order gRPC requires readable client certificate, key and CA files");
        }
        return file;
    }

    long create(PlanPurchase purchase) {
        if (orders == null) throw unavailable();

        var quote = PlanQuote.newBuilder().setPlanId(purchase.getPlanId()).setCoachId(purchase.getCoachId())
                .setTitle(purchase.getQuoteTitle()).setAmount(purchase.getQuoteAmount())
                .setCurrency(purchase.getQuoteCurrency()).setDurationDays(purchase.getQuoteDurationDays());
        var request = CreatePlanOrderRequest.newBuilder().setPurchaseReference(purchase.getId())
                .setAthleteId(purchase.getAthleteId()).setQuote(quote).build();
        CreatePlanOrderResponse order;
        try {
            order = orders.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS).createPlanOrder(request);
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.FAILED_PRECONDITION) {
                throw ApiException.conflict("ORDER_PRECONDITION");
            }
            if (e.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
                throw ApiException.conflict("ORDER_QUOTE_CONFLICT");
            }
            throw unavailable();
        }

        if (order.getOrderId() <= 0) {
            throw new ApiException(502, "ORDER_INVALID_RESPONSE", "Order returned an invalid response",
                    "پاسخ سرویس سفارش نامعتبر است");
        }
        return order.getOrderId();
    }

    static ApiException unavailable() {
        return new ApiException(503, "ORDER_UNAVAILABLE", "Order is temporarily unavailable", "سرویس سفارش موقتاً در دسترس نیست");
    }

    @PreDestroy
    void shutdown() {
        if (channel != null) channel.shutdownNow();
    }
}
