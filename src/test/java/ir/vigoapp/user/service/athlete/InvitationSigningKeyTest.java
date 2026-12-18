package ir.vigoapp.user.service.athlete;

import ir.vigoapp.user.outbox.OutboxWriter;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class InvitationSigningKeyTest {
    private JdbcTemplate db;
    private TransactionTemplate tx;

    @BeforeEach
    void database() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        db.execute(new ClassPathResource("db/migration/V24__athlete_invitation_signing_key.sql")
                .getContentAsString(UTF_8));
    }

    @Test
    void generatesDurableKeyAutomaticallyAndKeepsExistingHmacAlgorithm() throws Exception {
        var first = new InvitationSigningKey(db, "");
        byte[] key = tx.execute(status -> first.get());
        assertThat(key).hasSize(32);

        var restarted = new InvitationSigningKey(db, "");
        assertThat(restarted.get()).isEqualTo(key);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isOne();

        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String expected = HexFormat.of().formatHex(mac.doFinal("athlete@example.test\nAB12X".getBytes(UTF_8)));
        var mail = new InvitationMail(mock(OutboxWriter.class), restarted);
        assertThat(mail.digest("athlete@example.test", "AB12X")).isEqualTo(expected);
        assertThat(mail.digest("other@example.test", "AB12X")).isNotEqualTo(expected);
        assertThat(mail.digest("athlete@example.test", "XY123")).isNotEqualTo(expected);
    }

    @Test
    void preservesAnExplicitLegacyKeyEvenAfterRemovingEnvironmentSetting() {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 7);
        String previous = Base64.getEncoder().encodeToString(key);
        var legacy = new InvitationSigningKey(db, previous);
        byte[] imported = tx.execute(status -> legacy.get());
        assertThat(imported).isEqualTo(key);
        assertThat(new InvitationSigningKey(db, "").get()).isEqualTo(key);
    }

    @Test
    void rollbackDoesNotCacheUncommittedKey() {
        var signer = new InvitationSigningKey(db, "");
        byte[] rolledBack = tx.execute(status -> {
            byte[] generated = signer.get();
            status.setRollbackOnly();
            return generated;
        });
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isZero();
        byte[] durable = tx.execute(status -> signer.get());
        assertThat(durable).hasSize(32).isNotEqualTo(rolledBack);
        assertThat(new InvitationSigningKey(db, "").get()).isEqualTo(durable);
    }

    @Test
    void concurrentFirstIssuersUseOnePersistedKey() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            java.util.concurrent.Callable<byte[]> issue = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return tx.execute(status -> new InvitationSigningKey(db, "").get());
            };
            var first = pool.submit(issue);
            var second = pool.submit(issue);
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM athlete_invitation_signing_key", Integer.class)).isOne();
    }
}
