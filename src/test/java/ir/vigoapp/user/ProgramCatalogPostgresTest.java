package ir.vigoapp.user;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import ir.vigoapp.user.repository.ProgramCatalogRepository;
import ir.vigoapp.user.repository.ProgramCatalogRepository.Kind;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProgramCatalogPostgresTest {
    @Test
    void migrationAndOwnerScopedWritesPreserveArchivedIdsOnRealPostgres() throws Exception {
        try (var postgres = EmbeddedPostgres.builder().setPort(0).start()) {
            var source = postgres.getPostgresDatabase();
            Flyway.configure().dataSource(source).target("35").load().migrate();
            var db = new JdbcTemplate(source);
            db.execute("""
                    INSERT INTO users (id,email,password_hash,display_name,role,status,credentials_changed_at,created_at,updated_at)
                    VALUES (1,'coach@example.test','test','Coach','COACH','ACTIVE',now(),now(),now()),
                           (2,'other@example.test','test','Other','COACH','ACTIVE',now(),now(),now());
                    """);
            var repository = new ProgramCatalogRepository(db);
            record Example(Kind kind, String table, Map<String, Object> fields, String nameField) {}
            var examples = List.of(
                    new Example(Kind.EXERCISE, "exercise_catalog", Map.of("name", "Personal exercise", "category", "CORE"), "name"),
                    new Example(Kind.FOOD, "food_catalog", Map.of("name_fa", "Personal food", "category", "OTHER",
                            "serving_label", "100 g", "serving_grams", new BigDecimal("100"), "kcal", new BigDecimal("120.5"),
                            "protein_g", new BigDecimal("4"), "carb_g", new BigDecimal("20"), "fat_g", new BigDecimal("2.7")), "name_fa"),
                    new Example(Kind.SUPPLEMENT, "supplement_catalog", Map.of("name_fa", "Personal supplement",
                            "category", "OTHER", "default_unit", "CAPSULE"), "name_fa"));
            var archived = new LinkedHashMap<Example, Long>();
            for (var ex : examples) {
                long id = repository.insertOwn(ex.kind(), 1, ex.fields());
                assertThat(repository.deactivateOwn(ex.kind(), 1, id)).isOne();
                archived.put(ex, id);
                // V35 reserved names even after deletion.
                assertThatThrownBy(() -> repository.insertOwn(ex.kind(), 1, ex.fields())).isInstanceOf(DuplicateKeyException.class);
            }

            Flyway.configure().dataSource(source).target("36").load().migrate();

            for (var ex : examples) {
                long id = repository.insertOwn(ex.kind(), 1, ex.fields());
                long oldId = archived.get(ex);
                assertThat(id).isNotEqualTo(oldId);
                assertThat(repository.ownActive(ex.kind(), 1, oldId)).isEmpty();
                assertThat(repository.ownActive(ex.kind(), 1, id)).isPresent();
                assertThat(repository.ownActive(ex.kind(), 2, id)).isEmpty();
                assertThat(repository.patchOwn(ex.kind(), 2, id, Map.of(ex.nameField(), "Foreign update"))).isZero();
                assertThat(repository.deactivateOwn(ex.kind(), 2, id)).isZero();
                assertThat(repository.patchOwn(ex.kind(), 1, oldId, Map.of(ex.nameField(), "Deleted update"))).isZero();
                assertThatThrownBy(() -> repository.insertOwn(ex.kind(), 1, ex.fields())).isInstanceOf(DuplicateKeyException.class);
                long foreignId = repository.insertOwn(ex.kind(), 2, ex.fields());
                long globalId = db.queryForObject("SELECT min(id) FROM " + ex.table() + " WHERE scope='GLOBAL'", Long.class);
                assertThat(repository.patchOwn(ex.kind(), 1, globalId, Map.of(ex.nameField(), "Global update"))).isZero();
                assertThat(repository.deactivateOwn(ex.kind(), 1, globalId)).isZero();
                assertThat(repository.patchOwn(ex.kind(), 1, id, Map.of(ex.nameField(), "Updated personal item"))).isOne();
                assertThat(repository.deactivateOwn(ex.kind(), 1, id)).isOne();
                assertThat(db.queryForObject("SELECT count(*) FROM " + ex.table() + " WHERE id IN (?, ?) AND NOT is_active",
                        Integer.class, id, oldId)).isEqualTo(2);
                assertThat(repository.ownActive(ex.kind(), 2, foreignId)).isPresent();
            }
        }
    }
}
