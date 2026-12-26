[Engineering Guide](README.md) / History

# Release history and design records

These records describe particular revisions. A plan records intent, and a review records what was checked at the time. Use [current architecture](../ARCHI.md), [operations](operations.md) and [verification](verification.md) for today's procedures.

## Releases and reviews

- [Changelog overview](../2-changelog/changelog_table.md)
- **v1.2.0** · [Changes](../2-changelog/w5_v1.2.0.md) · [Review](../3-code-review/CR_w5_v1.2.0.md)
- **v1.1.0** · [Changes](../2-changelog/w4_v1.1.0.md) · [Review](../3-code-review/CR_w4_v1.1.0.md)
- [July 2026 project audit](../audit-2026-07-16.md)

## Earlier plans

- [Multiple-user support](../1-plans/F_1.1.0_multiple-user-support.plan.md)
- [Local operation and Quick Add](../1-plans/F_1.2.0_local-only-and-quick-add.plan.md)
- [Sync default fields](../1-plans/B_1.2.0_sync-default-field-updates.plan.md)
- [Tasks overview and Shortlist](../1-plans/tasks-overview-and-shortlist.plan.md)
- [Audit remediation](../1-plans/F_1.2.0_project-audit-remediation.plan.md)
- [Earlier development workflow](../1-plans/F_1.2.0_trip-explorer-workflow.plan.md)

## Legacy PocketBase only

**Stop before applying any of these procedures.** These records concern the old server schema. They cannot upgrade it into a current OpenTasks server. Preserve the old server, client installations and backups separately. For a new installation use [the current setup guide](../user-guide/sync/pocketbase-setup.md).

- [Ownership cutover and account replacement](../runbooks/pocketbase-multi-user-cutover.md)
- [Task workflows upgrade](../runbooks/task-workflows-upgrade.md)
- [Notes organization upgrade](../runbooks/notes-organization-upgrade.md)
