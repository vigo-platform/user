package ir.vigoapp.user;

import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

final class BrunoCoverage {
    private static final Set<String> FOLDERS = Set.of("Dashboards", "Coach Dashboard", "Coach Plan Setup",
            "Public Coaches and Plans", "Storage Integration", "Athlete Checkout and Subscriptions");
    private static final Pattern REQUEST = Pattern.compile(
            "(?m)^(get|post|put|delete|patch) \\{\\s+url: \\{\\{base_url}}([^?\\s]+)");

    private BrunoCoverage() {}

    static void verify(RequestMappingHandlerMapping mappings) throws IOException {
        verify(mappings, Set.of());
    }

    /** Additional folders are checked only when their flag-gated controllers are enabled in the test. */
    static void verify(RequestMappingHandlerMapping mappings, Set<String> additionalFolders) throws IOException {
        var folders = new TreeSet<String>(FOLDERS);
        folders.addAll(additionalFolders);
        var registered = new TreeSet<String>();
        var required = new TreeSet<String>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            String name = handler.getBeanType().getName();
            if (!name.startsWith("ir.vigoapp.user.api.")) return;
            boolean covered = name.contains(".api.plan.") || name.contains(".api.athlete.")
                    || Set.of("DashboardController", "CoachCardController", "PlanFileController")
                        .contains(handler.getBeanType().getSimpleName());
            for (var method : mapping.getMethodsCondition().getMethods()) {
                for (String path : mapping.getPatternValues()) {
                    String route = method.name() + " " + path.replaceAll("\\{[^{}]+}", ":id");
                    registered.add(route);
                    if (covered) required.add(route);
                }
            }
        });
        var requests = new TreeSet<String>();
        for (String folder : folders) {
            try (var files = Files.list(Path.of("api-collection/service", folder))) {
                for (var file : files.filter(f -> f.toString().endsWith(".bru") &&
                        !f.getFileName().toString().equals("folder.bru")).toList()) {
                    var matcher = REQUEST.matcher(Files.readString(file));
                    assertThat(matcher.find()).as("HTTP method and URL in %s", file).isTrue();
                    String route = matcher.group(1).toUpperCase(Locale.ROOT) + " "
                            + matcher.group(2).replaceAll("\\{\\{[^{}]+}}", ":id");
                    assertThat(registered).as("Spring mapping for %s", file).contains(route);
                    requests.add(route);
                }
            }
        }
        assertThat(required).contains("POST /api/v1/coaches/me/subscriptions/:id/program-files",
                "PUT /api/v1/users/me/subscriptions/:id/assessment", "GET /api/v1/admin/dashboard");
        assertThat(requests).as("Bruno coverage of enabled routes").containsAll(required);
    }
}
