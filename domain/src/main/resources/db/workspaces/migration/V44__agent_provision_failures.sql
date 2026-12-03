-- AN AGENT'S PROVISION FAILURES IN A ROW (qits-3007).
--
-- An agent whose workspace never came up is taken out of it and queued for another (qits-1233).
-- Until now nothing remembered how often that had happened beyond an in-memory backoff, so an
-- agent was requeued forever, through slot after slot, while its work item read PROVISIONING.
--
-- provision_failures counts the failures in a row with the same cause, provision_failure_cause is
-- that cause (the slot's runtime error with ids and numbers normalised), and
-- provision_failure_slots the workspace rows tried, comma-separated, newest last. A different
-- cause restarts the count; a start the daemon accepts clears all three; and at the limit the agent
-- is STOPPED instead of queued and its item blocked, which clears them too.
alter table agent_worktree add column provision_failures integer not null default 0;
alter table agent_worktree add column provision_failure_cause text;
alter table agent_worktree add column provision_failure_slots text;
