package eu.wohlben.qits.workspaces.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.ws.rs.ProcessingException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** qits-2953: the slug an event names its project by, and when qits-projects is asked for it. */
class ProjectSlugsTest {

  static final String QITS = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  static final String OTHER = "33333333-3333-7333-8333-333333333333";
  static final Instant T0 = Instant.parse("2026-12-05T00:00:00Z");

  final List<ProjectsProjects.Entry> listed = new ArrayList<>();
  final List<String> calls = new ArrayList<>();
  boolean failing;
  Optional<String> bearer = Optional.of("Bearer t");
  ProjectSlugs slugs;

  @BeforeEach
  void wire() {
    listed.add(entry(QITS, "qits"));
    slugs = ProjectSlugs.over(this::list, () -> bearer, Clock.fixed(T0, ZoneOffset.UTC));
  }

  /** A lambda, never a class implementing the {@code @Path} interface (Quarkus would serve it). */
  ProjectsProjects.ListResponse list(String authorization) {
    calls.add(authorization);
    if (failing) {
      throw new ProcessingException("qits-projects unreachable");
    }
    return new ProjectsProjects.ListResponse(List.copyOf(listed));
  }

  static ProjectsProjects.Entry entry(String id, String slug) {
    return new ProjectsProjects.Entry(new ProjectsProjects.Project(id, slug));
  }

  void at(Instant instant) {
    slugs.clock = Clock.fixed(instant, ZoneOffset.UTC);
  }

  @Test
  void aProjectIdIsNamedByItsSlugAndTheListIsKept() {
    assertEquals("qits", slugs.logicalId(QITS));
    assertEquals("qits", slugs.logicalId(QITS.toUpperCase()));
    assertEquals(List.of("Bearer t"), calls, "one read serves every lookup");
  }

  @Test
  void aValueThatIsNotAUuidGoesOutUnchangedAndUnasked() {
    assertEquals("qits", slugs.logicalId("qits"));
    assertEquals(null, slugs.logicalId(null));
    assertEquals(List.of(), calls);
  }

  @Test
  void anUnknownIdIsAskedAgainAtMostOnceAMinute() {
    assertEquals("qits", slugs.logicalId(QITS));
    listed.add(entry(OTHER, "telemetry"));
    assertEquals(OTHER, slugs.logicalId(OTHER), "within the floor the kept list answers");
    assertEquals(1, calls.size());

    at(T0.plus(ProjectSlugs.REFRESH_FLOOR).plusSeconds(1));
    assertEquals("telemetry", slugs.logicalId(OTHER));
    assertEquals(2, calls.size());
  }

  @Test
  void aRenamedSlugShowsOnceTheListIsOld() {
    assertEquals("qits", slugs.logicalId(QITS));
    listed.set(0, entry(QITS, "qits-renamed"));
    at(T0.plus(ProjectSlugs.MAX_AGE).minusSeconds(1));
    assertEquals("qits", slugs.logicalId(QITS));

    at(T0.plus(ProjectSlugs.MAX_AGE).plusSeconds(1));
    assertEquals("qits-renamed", slugs.logicalId(QITS));
  }

  @Test
  void anOutageKeepsTheIdAndTheLastListWhileItLasts() {
    failing = true;
    assertEquals(QITS, slugs.logicalId(QITS), "nothing read yet: the id goes out");
    assertEquals(QITS, slugs.logicalId(QITS), "and the failure is not retried within the floor");
    assertEquals(1, calls.size());

    failing = false;
    at(T0.plus(ProjectSlugs.REFRESH_FLOOR).plusSeconds(1));
    assertEquals("qits", slugs.logicalId(QITS));

    failing = true;
    at(T0.plus(ProjectSlugs.MAX_AGE).plus(ProjectSlugs.REFRESH_FLOOR).plusSeconds(2));
    assertEquals("qits", slugs.logicalId(QITS), "the last list read still answers");
  }

  @Test
  void noBearerMeansNoReadAndTheId() {
    bearer = Optional.empty();
    assertEquals(QITS, slugs.logicalId(QITS));
    assertEquals(List.of(), calls);
  }
}
