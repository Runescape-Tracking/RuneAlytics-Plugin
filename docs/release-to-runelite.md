# Releasing RuneAlytics to the RuneLite Plugin Hub

RuneLite doesn't take our code. Its list, [runelite/plugin-hub](https://github.com/runelite/plugin-hub), has one small file for
us, `plugins/runealytics`, which says **which commit of our plugin** players get. A release means changing one line in that file,
`commit=`, through a pull request that RuneLite reviews.

| Repository | What it is for |
|---|---|
| [RuneAlytics-Plugin](https://github.com/Runescape-Tracking/RuneAlytics-Plugin) | Our code |
| [Runescape-Tracking/plugin-hub](https://github.com/Runescape-Tracking/plugin-hub) | Our copy (fork) of RuneLite's list |
| [runelite/plugin-hub](https://github.com/runelite/plugin-hub) | RuneLite's own list, where the pull request goes |

## Before you start

- [ ] If the plugin sends something new, the website that receives it is live on **main**. The plugin only talks to runealytics.com.
- [ ] The version is raised in `build.gradle` and in `RuneAlyticsSettingsPanel.java`.
- [ ] **Plugin Hub Checks** is green on the version branch.
- [ ] Somebody has tried the plugin in the game.
- [ ] No earlier RuneAlytics pull request is [still open at RuneLite](https://github.com/runelite/plugin-hub/pulls?q=is%3Apr+runealytics).
      If one is, see "Changing a pull request that is still open" below.

## Step 1: Merge the version into master

1. In RuneAlytics-Plugin, open the pull request from the version branch (for example `V2.1.3`) to `master`.
2. Wait for the green check and click **Merge pull request**.

## Step 2: Make the submission commit

RuneLite gets a version without our tests and tools. A workflow makes it.

1. In RuneAlytics-Plugin, open **Actions**.
2. On the left, choose **Make Submission Branch**.
3. Click **Run workflow**, leave both fields on `master`, and click the green **Run workflow**.
4. Wait for the green check, about a minute.
5. Open the run. Under **Submission branch updated**, copy the commit (SHA): 40 letters and digits.

> Every run makes a new SHA, also for the same code. Always use the one from the **last** run. Pushing a tag such as `v2.1.3`
> starts the workflow too, so make the tag first and copy the SHA afterwards.

## Step 3: Bring our fork up to date

1. Open [Runescape-Tracking/plugin-hub](https://github.com/Runescape-Tracking/plugin-hub).
2. Click **Sync fork**, then **Update branch**.
3. It should now say "This branch is up to date with runelite/plugin-hub:master".

## Step 4: Put the new commit in the file

1. In the fork, open `plugins/runealytics`
   ([edit it directly](https://github.com/Runescape-Tracking/plugin-hub/edit/master/plugins/runealytics)) and click the pencil.
2. Replace only what is after `commit=` with the SHA from step 2:

   ```
   repository=https://github.com/Runescape-Tracking/RuneAlytics-Plugin.git
   commit=PASTE_THE_SHA_HERE
   warning=... (leave as it is)
   authors=mrtms,cshunton
   ```

   Change `warning=` only when the plugin starts sending another kind of information.
3. Click **Commit changes...**
4. Commit message: the version and what is new, for example `Update RuneAlytics to 2.1.3: raid points, delves and waves`
5. Choose **Create a new branch for this commit and start a pull request**. Name it, for example, `runealytics-2.1.3`.
6. Click **Propose changes**.

## Step 5: Open the pull request at RuneLite

GitHub first suggests our own fork as the target. That has to change.

1. Click **compare across forks**.
2. Set **base repository** to `runelite/plugin-hub` and **base** to `master`.
3. **Head repository** stays `Runescape-Tracking/plugin-hub`, **compare** is your new branch.
4. Check that it says **1 file changed**, with only the `commit=` line in red and green.
5. Click **Create pull request**. Always give it a real title and say what changed:

   ```
   Title: Update RuneAlytics to X.Y.Z: <what is new, in a few words>

   ## What changed
   - <each new feature or fix, one line>

   ## Data sent to runealytics.com
   - <what is new, or "Nothing new">
   ```
6. Click **Create pull request** again.

## Step 6: Until it is live

- An automatic check builds the plugin. If it turns red, open its details: the reason is there.
- A RuneLite reviewer looks at it. This can take days or weeks. Answer their questions in the pull request.
- Once it is merged, RuneLite hands the update to players by itself.

### Changing a pull request that is still open

Don't open a second one. Fix the code, merge it into `master`, do step 2 again, and change `commit=` on **the branch of the open
pull request** in our fork. The pull request updates itself.

## If something goes wrong

| What you see | What to do |
|---|---|
| Make Submission Branch is red | Open the run and the red step. It is usually code that doesn't compile or that RuneLite doesn't allow. Fix it on master and run it again. |
| The build at RuneLite can't find the commit | The SHA is incomplete, or from an older run. Copy the last one again. |
| More than one file changed | The fork was not up to date. Do step 3 and start step 4 again with a new branch. |
| The pull request went to our own fork | Close it and do step 5 again with `runelite/plugin-hub` as base repository. |
