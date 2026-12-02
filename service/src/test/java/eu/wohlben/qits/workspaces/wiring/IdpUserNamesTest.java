package eu.wohlben.qits.workspaces.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.workspaces.wiring.IdpUserSubjects.SubjectView;
import jakarta.ws.rs.ProcessingException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** The subject-to-username resolver (qits-2953, as qits-2958 built it): people looked up and kept, the rest unchanged. */
class IdpUserNamesTest {

  private static final String ANNA = "0e6b4f39-6f0e-4a55-9a1e-0c3a1e7c2a11";

  private final MovableClock clock = new MovableClock();

  private final FakeIdp idp = new FakeIdp();

  private IdpUserNames names(Optional<String> bearer) {
    return IdpUserNames.over(idp.client(), bearerOf(bearer), clock);
  }

  @Test
  void aPersonIsNamedByTheirUsername() {
    idp.answer = List.of(new SubjectView(ANNA, "anna"));
    assertEquals(Optional.of("anna"), names(Optional.of("Bearer t")).of(ANNA));
    assertEquals(List.of("Bearer t"), idp.calls);
  }

  @Test
  void anAgentsClientIdPassesThroughUnasked() {
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.of("tok-workspace-agent-x"), names.of("tok-workspace-agent-x"));
    assertEquals(Optional.empty(), names.of(null));
    assertEquals(Optional.empty(), names.of(" "));
    assertEquals(List.of(), idp.calls);
  }

  @Test
  void aFreshListIsKeptAndAStaleOneReread() {
    idp.answer = List.of(new SubjectView(ANNA, "anna"));
    IdpUserNames names = names(Optional.of("Bearer t"));
    names.of(ANNA);
    clock.advance(IdpUserNames.FRESH.minusSeconds(1));
    assertEquals(Optional.of("anna"), names.of(ANNA));
    assertEquals(1, idp.calls.size());
    idp.answer = List.of(new SubjectView(ANNA, "anna-renamed"));
    clock.advance(Duration.ofSeconds(2));
    assertEquals(Optional.of("anna-renamed"), names.of(ANNA));
    assertEquals(2, idp.calls.size());
  }

  @Test
  void anUnknownPersonIsLeftOutAndAskedAgainOnlyAfterTheRetryPause() {
    idp.answer = List.of();
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.empty(), names.of(ANNA));
    assertEquals(Optional.empty(), names.of(ANNA));
    assertEquals(1, idp.calls.size());
    idp.answer = List.of(new SubjectView(ANNA, "anna"));
    clock.advance(IdpUserNames.RETRY_AFTER);
    assertEquals(Optional.of("anna"), names.of(ANNA));
  }

  @Test
  void anOutageLeavesTheNameOutOrKeepsTheLastOneRead() {
    idp.failing = true;
    IdpUserNames names = names(Optional.of("Bearer t"));
    assertEquals(Optional.empty(), names.of(ANNA));
    idp.failing = false;
    idp.answer = List.of(new SubjectView(ANNA, "anna"));
    clock.advance(IdpUserNames.RETRY_AFTER);
    assertEquals(Optional.of("anna"), names.of(ANNA));
    idp.failing = true;
    clock.advance(IdpUserNames.FRESH);
    assertEquals(Optional.of("anna"), names.of(ANNA));
  }

  @Test
  void withoutABearerIdpIsNotAsked() {
    idp.answer = List.of(new SubjectView(ANNA, "anna"));
    assertEquals(Optional.empty(), names(Optional.empty()).of(ANNA));
    assertEquals(List.of(), idp.calls);
  }

  private static Supplier<Optional<String>> bearerOf(Optional<String> authorization) {
    return () -> authorization;
  }

  private static final class FakeIdp {
    /**
     * A lambda, never a class implementing the {@code @Path} interface: Quarkus would serve such a
     * class as an endpoint of this application.
     */
    IdpUserSubjects client() {
      return this::listUserSubjects;
    }

    List<SubjectView> answer = List.of();
    boolean failing;
    final List<String> calls = new ArrayList<>();

    List<SubjectView> listUserSubjects(String authorization) {
      calls.add(authorization);
      if (failing) {
        throw new ProcessingException("idp unreachable");
      }
      return answer;
    }
  }

  private static final class MovableClock extends Clock {
    private Instant now = Instant.parse("2026-12-02T12:00:00Z");

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }
  }
}
