package eu.wohlben.qits.workspaces.control;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test double for {@link WorkItemBlocker} (qits-3007): records every block, sends nothing.
 * Recording only, so being a bean for every {@code @QuarkusTest} in the module changes no other
 * test.
 */
@ApplicationScoped
public class FakeWorkItemBlocker implements WorkItemBlocker {

  public record Block(String workId, String reason) {}

  private final List<Block> blocks = new CopyOnWriteArrayList<>();

  @Override
  public Outcome block(String workId, String reason) {
    blocks.add(new Block(workId, reason));
    return Outcome.BLOCKED;
  }

  public List<Block> blocksFor(String workId) {
    return blocks.stream().filter(b -> b.workId().equals(workId)).toList();
  }
}
