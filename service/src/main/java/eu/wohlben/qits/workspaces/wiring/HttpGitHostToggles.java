package eu.wohlben.qits.workspaces.wiring;

import eu.wohlben.qits.workspaces.control.GitHostBearer;
import eu.wohlben.qits.workspaces.control.GitHostToggles;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The githost toggles, read from qits-toggles' {@code GET
 * /toggles/api/toggle/<slug>/boolean} ({@link TogglesBooleans}, the {@code TogglesContract} pact)
 * with this service's own {@code qits} bearer (qits-3142). Remove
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

  private final Map<String, Answer> answers = new ConcurrentHashMap<>();
  private volatile long lastWarnNanos;
  private volatile boolean warned;

  /** Package-private so a test reads through a fake and steps the clock. */
  Reader reader = this::readOverHttp;

  LongSupplier clock = System::nanoTime;

  /** The client for the base it was built for; rebuilt only when {@code qits.toggles.url} differs. */
  private record Client(String base, TogglesBooleans api) {}

  private volatile Client client;

  /** The generated client for {@code base}, with the short timeouts on connect and read. */
  private TogglesBooleans api(String base) {
    Client current = client;
    if (current == null || !current.base().equals(base)) {
      current =
          new Client(
              base,
              QuarkusRestClientBuilder.newBuilder()
                  .baseUri(URI.create(base))
                  .connectTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                  .readTimeout(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                  .build(TogglesBooleans.class));
      client = current;
    }
    return current.api();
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
    String answer = api(base).get("Bearer " + token.get(), slug);
    String body = answer == null ? "" : answer.trim();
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
