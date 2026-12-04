package eu.wohlben.qits.workspaces.wiring;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.workspaces.control.GitHostBearer;
import eu.wohlben.qits.workspaces.control.GitHostToggles;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The githost toggles, read from qits-toggles' {@code GET
 * /toggles/api/toggle/<slug>/boolean} with this service's own {@code qits} bearer (qits-3142). Remove
 * with qits-3168, together with the toggles.
 *
 * <p>An answer is kept {@link #CACHE} at most, so a flip back takes effect at once. Off — today's
 * behaviour — when the toggle answers false, when {@code qits.toggles.url} is blank, when there is
 * no bearer, and when the call fails or takes longer than {@link #TIMEOUT}. A failure is logged at
 * WARN at most once a minute.
 */
@ApplicationScoped
public class HttpGitHostToggles implements GitHostToggles {

  private static final Logger LOG = Logger.getLogger(HttpGitHostToggles.class);

  static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration CACHE = Duration.ofSeconds(3);
  static final Duration WARN_EVERY = Duration.ofMinutes(1);

  /** What a toggle read comes to: the answer, or empty when it could not be read. */
  interface Reader {
    Optional<Boolean> read(String slug) throws Exception;
  }

  private record Answer(boolean on, long atNanos) {}

  @ConfigProperty(name = "qits.toggles.url")
  Optional<String> togglesUrl;

  @Inject GitHostBearer bearer;

  /** Wraps the HttpClient: a CLIENT span and the caller and chain headers on every call. */
  @Inject QitsHttpClients clients;

  private final Map<String, Answer> answers = new ConcurrentHashMap<>();
  private volatile long lastWarnNanos;
  private volatile boolean warned;

  /** Package-private so a test reads through a fake and steps the clock. */
  Reader reader = this::readOverHttp;

  LongSupplier clock = System::nanoTime;

  private volatile HttpClient http;

  private HttpClient http() {
    HttpClient client = http;
    if (client == null) {
      HttpClient raw = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
      client = clients == null ? raw : clients.wrap(raw);
      http = client;
    }
    return client;
  }

  @Override
  public boolean on(String slug) {
    long now = clock.getAsLong();
    Answer cached = answers.get(slug);
    if (cached != null && now - cached.atNanos() < CACHE.toNanos()) {
      return cached.on();
    }
    boolean on;
    try {
      on = reader.read(slug).orElse(false);
    } catch (Exception e) {
      warn(now, "Could not read toggle " + slug + ", treating it as off: " + e);
      on = false;
    }
    answers.put(slug, new Answer(on, now));
    return on;
  }

  private Optional<Boolean> readOverHttp(String slug) throws Exception {
    String base = togglesUrl == null ? "" : togglesUrl.orElse("").trim();
    if (base.isEmpty()) {
      return Optional.empty();
    }
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    Optional<String> token = bearer == null ? Optional.empty() : bearer.token();
    if (token.isEmpty()) {
      throw new IllegalStateException("no bearer for qits-toggles");
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(base + "/toggles/api/toggle/" + slug + "/boolean"))
            .timeout(TIMEOUT)
            .header("Authorization", "Bearer " + token.get())
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> response = http().send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new IllegalStateException("qits-toggles answered " + response.statusCode());
    }
    String body = response.body() == null ? "" : response.body().trim();
    if (body.equals("true")) {
      return Optional.of(true);
    }
    if (body.equals("false")) {
      return Optional.of(false);
    }
    throw new IllegalStateException("qits-toggles answered neither true nor false");
  }

  private void warn(long now, String message) {
    if (!warned || now - lastWarnNanos >= WARN_EVERY.toNanos()) {
      warned = true;
      lastWarnNanos = now;
      LOG.warn(message);
    }
  }
}
