# UJobs

A modern jobs plugin for Paper/Folia servers.

Unlike traditional jobs plugins, players do not need to manually join a job; they earn progress in every job simultaneously while they play.

## What this project is

`UJobs` is a skills/jobs system plugin built for Paper servers from 1.21 up to 26.4. The jar is compiled against the 1.21 API (Java 21), so it keeps running on 1.21.x and also loads on 26.x (which requires Java 25 on the server side). To check compatibility with 26.4, run `mvn clean compile -Ppaper-26` on JDK 25. It tracks player actions (like mining, farming, combat, fishing, trading, and more), awards XP and money per configured job action, and presents progression with in-game GUIs, leaderboards, placeholders, boss bars, NPC/hologram integrations, and flexible storage backends (`pdc`, `sqlite`, `mysql`, `postgresql`).

## Download

[![Available at Modrinth](https://img.shields.io/badge/Available%20at-Modrinth-1BD96A?style=for-the-badge&logo=modrinth&logoColor=white)](https://modrinth.com/plugin/ujobs)

https://modrinth.com/plugin/ujobs

## Wiki

Documentation and setup guides are available on the GitHub Wiki:

- https://github.com/UsainSrht/UJobs/wiki

## Build

### Requirements

- Java `21`
- Maven `3.9+`

### Build from source

```bash
mvn clean package
```

Output jar:

- `target/UJobs-<version>.jar`

## Addon API

Other plugins can add jobs, actions and rewards, or modify existing jobs, through `UJobsAPI`. UJobs works with or
without any addon, and an addon can come and go freely.

```yaml
# addon's paper-plugin.yml
dependencies:
  server:
    UJobs:
      load: BEFORE
      required: true   # or false + a runtime check, if the addon should also work without UJobs
```

```java
UJobsAPI api = UJobsAPI.get();

// a new job, shown as long as your plugin is enabled
Job miner = Job.builder().id("my_miner").name(Component.text("Miner")).icon(Material.IRON_PICKAXE).build();
api.registerJob(this, miner);

// your own action type, fire it from your own listeners
Action harvest = Action.custom("my_harvest", "<gray>Harvest</gray> <value>");
api.registerAction(harvest);
api.addActionToJob(this, "my_miner", harvest, "wheat", new Job.ActionReward(2.5, 1));
// ... later, in your listener:
api.processAction(player, harvest, "wheat", 1);

// extra rewards / tweaks on jobs from jobs.yml or other addons
api.addActionToJob(this, "farmer", harvest, "carrot", new Job.ActionReward(1, 0));
api.modifyJob(this, "farmer", job -> job.setLevelEquation("<next_level>*<next_level>*8")); // must be idempotent
```

What happens when an addon is not there:

- Its jobs are hidden (not in the gui, not earning, no placeholders). Its extra actions and modifications are removed.
- Player progress, money totals and leaderboard entries of its jobs are **kept** in storage and `leaderboard.yml`,
  and come back untouched when the addon registers its jobs again, whenever that is.
- Everything is re-applied after `/jobs reload`.
- Job ids may only contain lowercase letters, digits and `. _ - /` (they are used as storage keys).
- Existing `jobs.yml` jobs are never deleted by an addon. Removing an action that is defined in `jobs.yml` only lasts until the next reload.

If you call the overloads without a plugin (`registerJob(job)`), UJobs detects the calling plugin itself.

## Contribute

Contributions are welcome.

1. Fork the repository.
2. Create a feature branch.
3. Make your changes with clear commit messages.
4. Open a Pull Request with a short description and test notes.

If you are unsure where to start, open an issue with your proposal first.
