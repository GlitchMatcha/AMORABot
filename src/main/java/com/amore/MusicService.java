package com.amore;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.emoji.EmojiUnion;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.FileUpload;

/** Daily Song of the Day: selection, voting, listening streaks, vinyls, sponsorships, thread rewards, recaps. */
public final class MusicService {

    private MusicService() {
    }

    static final Color PINK = new Color(255, 105, 180);

    static final String DAILY_CHANNEL_ID = env("DAILY_SONG_CHANNEL_ID");
    static final String LOUNGE_CHANNEL_ID = env("LOUNGE_CHANNEL_ID");
    static final String STREAK_ROLE_ID = env("MUSIC_STREAK_ROLE_ID");
    static final String STREAK_ELITE_ROLE_ID = env("MUSIC_STREAK_ELITE_ROLE_ID");
    static final int POST_HOUR_UTC = parseHour(System.getenv("DAILY_SONG_POST_HOUR_UTC"));
    /** The public website (its {@code /music} page votes and marks listens too); no trailing slash. */
    static final String SITE_URL = (env("AMORA_SITE_URL") == null ? "https://169-58-194-138.sslip.io" : env("AMORA_SITE_URL"))
            .replaceAll("/+$", "");
    /** bot_state key holding the id of the opt-in "📻 Radio Club" ping role. */
    static final String PING_ROLE_STATE = "music_ping_role";
    static final String PING_ROLE_NAME = "📻 Radio Club";

    static final int SPONSOR_COST = 150;
    static final long SPONSOR_COOLDOWN_MS = TimeUnit.DAYS.toMillis(7);
    static final int CRATE_COST = 40;
    static final int CRATE_DUPLICATE_REFUND = 10;
    static final int THREAD_REWARD_SLOTS = 5;
    static final int THREAD_REWARD_SPARKS = 2;
    static final long FEATURE_LIFETIME_MS = TimeUnit.HOURS.toMillis(26);
    static final int STREAK_ROLE_DAYS = 7;
    static final int STREAK_ELITE_DAYS = 30;

    static final ScheduledExecutorService SCHEDULER = Executors.newScheduledThreadPool(2);
    static final ExecutorService WORKERS = Executors.newFixedThreadPool(4);

    /** thread id -> feature key ("" = not a song thread). Bounded; cleared when full. */
    private static final Map<String, String> THREAD_FEATURES = new ConcurrentHashMap<>();

    private static String env(String key) {
        String v = System.getenv(key);
        if (v == null) return null;
        v = v.trim().replaceAll("^\"|\"$", "");
        return v.isBlank() ? null : v;
    }

    static int parseHour(String raw) {
        try {
            int hour = Integer.parseInt(raw == null ? "" : raw.trim());
            return hour >= 0 && hour <= 23 ? hour : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static MusicRepository repo() {
        return MusicRepository.get();
    }

    static DatabaseManager db() {
        return DatabaseManager.getInstance();
    }

    static LocalDate todayUtc() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    // ================================================================ themes

    public enum Theme {
        MELLOW_MONDAY(DayOfWeek.MONDAY, "chill", "Mellow Monday"),
        UNDERRATED_WEDNESDAY(DayOfWeek.WEDNESDAY, "underrated", "Underrated Wednesday"),
        THROWBACK_THURSDAY(DayOfWeek.THURSDAY, "throwback", "Throwback Thursday"),
        HYPE_FRIDAY(DayOfWeek.FRIDAY, "hype", "Hype Friday"),
        SOFT_SUNDAY(DayOfWeek.SUNDAY, "acoustic", "Soft Sunday");

        final DayOfWeek day;
        final String tag;
        final String label;

        Theme(DayOfWeek day, String tag, String label) {
            this.day = day;
            this.tag = tag;
            this.label = label;
        }

        static Theme forDay(DayOfWeek day) {
            for (Theme t : values()) if (t.day == day) return t;
            return null;
        }
    }

    // ================================================================ lifecycle

    public static void start(JDA jda) {
        MusicRepository.get(); // run schema migration at boot, not on first interaction
        if (MIKU_BOT_ID == null) {
            System.out.println("MIKU_BOT_ID is not set: Song of the Day thread replies will not earn Sparks.");
        }
        SCHEDULER.scheduleAtFixedRate(() -> {
            try {
                tick(jda);
            } catch (Throwable t) {
                System.err.println("Music scheduler error: " + t.getMessage());
                t.printStackTrace();
            }
        }, 30, 60, TimeUnit.SECONDS);
    }

    private static void tick(JDA jda) {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        settleExpiredFeatures(jda);

        if (DAILY_CHANNEL_ID != null && now.getHour() >= POST_HOUR_UTC) {
            String today = now.toLocalDate().toString();
            if (!today.equals(db().getBotState("daily_song_last_post_date"))) {
                postDaily(jda, true);
            }
        }

        MusicBattle.tick(jda);

        if (now.getDayOfMonth() == 1 && now.getHour() >= POST_HOUR_UTC) {
            YearMonth previous = YearMonth.from(now).minusMonths(1);
            String key = "music_recap_" + previous;
            if (db().getBotState(key) == null && postRecap(jda, previous)) {
                db().setBotState(key, "posted");
            }
        }
    }

    // ================================================================ daily post

    /** Posts a Song of the Day. {@code lockForToday=false} is a staff bonus drop that does not replace the scheduled one. */
    public static synchronized boolean postDaily(JDA jda, boolean lockForToday) {
        if (DAILY_CHANNEL_ID == null) return false;
        TextChannel channel = jda.getTextChannelById(DAILY_CHANNEL_ID);
        if (channel == null) return false;

        LocalDate today = todayUtc();
        Theme theme = Theme.forDay(today.getDayOfWeek());

        MusicRepository.Sponsor sponsor = null;
        MusicRepository.Song song = null;
        for (MusicRepository.Sponsor s : repo().pendingSponsors()) {
            MusicRepository.Song candidate = repo().songById(s.songId());
            if (candidate != null && candidate.active()) {
                sponsor = s;
                song = candidate;
                break;
            }
        }
        boolean themed = false;
        if (song == null && theme != null) {
            song = pickWeighted(theme.tag);
            themed = song != null;
        }
        if (song == null) song = pickWeighted(null);
        if (song == null) return false;

        settleBefore(jda, System.currentTimeMillis());

        long now = System.currentTimeMillis();
        String key = lockForToday ? today.toString() : today + "-bonus-" + (now / 1000);
        if (lockForToday && repo().feature(key) != null) {
            db().setBotState("daily_song_last_post_date", today.toString());
            return false;
        }

        String themeLabel = themed ? theme.label : null;
        int number = lockForToday ? repo().countScheduledFeatures() + 1 : 0;
        EmbedBuilder embed = dailyEmbed(song, themeLabel, sponsor, number);
        String artwork = MusicArt.artworkUrl(song.link());
        if (artwork != null) embed.setImage(artwork);

        Role radio = lockForToday ? radioRole(channel.getGuild()) : null; // bonus drops never ping
        Message message;
        try {
            MessageCreateAction send = channel.sendMessageEmbeds(embed.build())
                    .setComponents(dailyRows(key, song, new MusicRepository.Tally(0, 0, 0), false, radio != null));
            if (radio != null) {
                send = send.setContent(radio.getAsMention() + " 📻 A new song just dropped on AMORA Radio!")
                        .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class))
                        .mentionRoles(radio.getId());
            }
            message = send.complete();
        } catch (Exception e) {
            System.out.println("❌ Failed to post daily song recommendation.");
            e.printStackTrace();
            return false;
        }

        repo().insertFeature(new MusicRepository.Feature(key, today.toString(), song.songId(), channel.getId(),
                message.getId(), null, themeLabel, sponsor == null ? null : sponsor.userId(), false, now));
        repo().markFeatured(song.songId(), now);
        if (sponsor != null) repo().closeSponsor(sponsor.id(), "posted", key);
        if (lockForToday) db().setBotState("daily_song_last_post_date", today.toString());

        final MusicRepository.Song posted = song;
        message.createThreadChannel(SongMetadata.truncate(song.displayTitle() + " - " + song.displayArtist(), 95))
                .queue(thread -> {
                    repo().setFeatureThread(key, thread.getId());
                    rememberThread(thread.getId(), key);
                    thread.sendMessage("What do you think of this one? The first " + THREAD_REWARD_SLOTS
                            + " people to share a real opinion here get " + THREAD_REWARD_SPARKS + " Sparks.").queue();
                }, err -> System.err.println("Could not open song thread: " + err.getMessage()));

        if (LOUNGE_CHANNEL_ID != null) {
            TextChannel lounge = jda.getTextChannelById(LOUNGE_CHANNEL_ID);
            if (lounge != null) {
                lounge.sendMessage("📻 AMORA Radio: Today's song is up in <#" + DAILY_CHANNEL_ID + ">: **" + posted.displayTitle()
                        + "** by " + posted.displayArtist() + ". Go give it a listen!").queue();
            }
        }
        return true;
    }

    /** {@code number} is the Song of the Day count including this one, or 0 for a staff bonus drop. */
    private static EmbedBuilder dailyEmbed(MusicRepository.Song song, String themeLabel, MusicRepository.Sponsor sponsor,
                                           int number) {
        StringBuilder desc = new StringBuilder();
        if (themeLabel != null) desc.append("**").append(themeLabel).append("**\n\n");
        desc.append("**").append(song.displayTitle()).append("**\n")
                .append("by ").append(song.displayArtist()).append("\n\n")
                .append("Suggested by ").append(song.creditLine()).append("\n");
        if (sponsor != null) desc.append("Sponsored by <@").append(sponsor.userId()).append(">\n");
        desc.append("\nVote below or on the AMORA website, and hit **Listened** once you've heard it to keep your streak going.");

        EmbedBuilder eb = new EmbedBuilder()
                .setColor(PINK)
                .setTitle(number > 0 ? "📻 AMORA Radio · Song of the Day #" + number : "📻 AMORA Radio · Bonus Song")
                .setDescription(desc.toString())
                .addField("Source", song.source(), true)
                .addField("Song ID", "#" + song.songId(), true)
                .setFooter("AMORA Radio • Vote here or on the website • Voting closes when the next song drops", null);
        List<String> tags = SongMetadata.tagList(song.tags());
        if (!tags.isEmpty()) eb.addField("Tags", "`" + String.join("` `", tags) + "`", true);
        return eb;
    }

    /** Vote row + Listened / Open song / website link, and the Radio Club "Notify me" toggle when {@code notify}. */
    static List<ActionRow> dailyRows(String key, MusicRepository.Song song, MusicRepository.Tally t, boolean closed, boolean notify) {
        ActionRow votes = ActionRow.of(
                Button.secondary("music:vote:" + key + ":" + MusicRepository.VOTE_FIRE, String.valueOf(t.fire()))
                        .withEmoji(Emoji.fromUnicode("🔥")).withDisabled(closed),
                Button.secondary("music:vote:" + key + ":" + MusicRepository.VOTE_LIKE, String.valueOf(t.like()))
                        .withEmoji(Emoji.fromUnicode("🙂")).withDisabled(closed),
                Button.secondary("music:vote:" + key + ":" + MusicRepository.VOTE_MEH, String.valueOf(t.meh()))
                        .withEmoji(Emoji.fromUnicode("💤")).withDisabled(closed));
        List<Button> actions = new ArrayList<>(List.of(
                Button.success("music:listen:" + key, "Listened").withEmoji(Emoji.fromUnicode("🎧")).withDisabled(closed),
                Button.link(song.link(), "Open song"),
                Button.link(SITE_URL + "/music#today", "Vote on the website")));
        if (notify) actions.add(Button.secondary("music:notify", "Notify me").withEmoji(Emoji.fromUnicode("🔔")));
        return List.of(votes, ActionRow.of(actions));
    }

    /** Scheduled drops are keyed by their date; staff bonus drops by "date-bonus-seconds". */
    static boolean isScheduled(String featureKey) {
        return !featureKey.contains("-bonus-");
    }

    /** Redraws a drop's buttons (vote counts, closed state) by channel + message id, so it works without an interaction. */
    private static void refreshButtons(JDA jda, MusicRepository.Feature feature, MusicRepository.Song song,
                                       MusicRepository.Tally tally, boolean closed) {
        if (feature.channelId() == null || feature.messageId() == null) return;
        TextChannel channel = jda.getTextChannelById(feature.channelId());
        if (channel == null) return;
        boolean notify = isScheduled(feature.featureKey()) && radioRole(channel.getGuild()) != null;
        channel.editMessageComponentsById(feature.messageId(), dailyRows(feature.featureKey(), song, tally, closed, notify))
                .queue(s -> {}, e -> {});
    }

    /** Weighted pick among the 25 least recently featured songs: well-rated and never-featured songs are favoured. */
    static MusicRepository.Song pickWeighted(String tag) {
        List<MusicRepository.Song> candidates = repo().leastRecentlyFeatured(tag, 25);
        if (candidates.isEmpty()) return null;
        Map<Integer, MusicRepository.Tally> tallies = repo().songTallies();
        double[] weights = new double[candidates.size()];
        double sum = 0;
        for (int i = 0; i < candidates.size(); i++) {
            MusicRepository.Song s = candidates.get(i);
            MusicRepository.Tally t = tallies.get(s.songId());
            double w = (t != null && t.total() >= 2) ? 2.0 + t.average() : 2.0; // 1.0 .. 4.0
            if (s.lastFeaturedAt() == 0) w *= 1.5;
            weights[i] = w;
            sum += w;
        }
        double roll = ThreadLocalRandom.current().nextDouble(sum);
        for (int i = 0; i < weights.length; i++) {
            roll -= weights[i];
            if (roll < 0) return candidates.get(i);
        }
        return candidates.get(candidates.size() - 1);
    }

    // ================================================================ voting & listening

    /** Outcome of a vote; {@code error} is set (and nothing changed) when the vote was refused. */
    record VoteResult(String error, String message, MusicRepository.Tally tally) {
    }

    /** Outcome of a listen; {@code already} when this member had marked the drop before (nothing changed then). */
    record ListenResult(String error, String message, boolean already, int streak, int best, int sparks) {
    }

    /** Outcome of a Radio Club change; {@code on} = the member has the role now. */
    record NotifyResult(String error, String message, boolean on) {
    }

    /** A role created (or found) for the Radio Club. */
    record PingRole(Role role, boolean created) {
    }

    public static void handleVote(ButtonInteractionEvent event, String key, int vote) {
        event.deferReply(true).queue();
        VoteResult r = vote(event.getJDA(), key, event.getUser().getId(), vote);
        event.getHook().sendMessage(r.error() != null ? r.error() : r.message()).queue();
    }

    public static void handleListen(ButtonInteractionEvent event, String key) {
        event.deferReply(true).queue();
        ListenResult r = listen(event.getGuild(), key, event.getUser().getId());
        event.getHook().sendMessage(r.error() != null ? r.error() : r.message()).queue();
    }

    /** The 🔔 button toggles the Radio Club role for whoever presses it. */
    public static void handleNotify(ButtonInteractionEvent event) {
        event.deferReply(true).queue();
        Guild guild = event.getGuild();
        String userId = event.getUser().getId();
        WORKERS.execute(() -> {
            NotifyResult r = setRadioClub(guild, userId, null);
            event.getHook().sendMessage(r.error() != null ? r.error() : r.message()).queue();
        });
    }

    /** A vote from the 🔥 / 🙂 / 💤 buttons or the website; redraws the drop's vote counts on success. */
    static VoteResult vote(JDA jda, String key, String userId, int vote) {
        if (vote != MusicRepository.VOTE_FIRE && vote != MusicRepository.VOTE_LIKE && vote != MusicRepository.VOTE_MEH) {
            return new VoteResult("  That isn't a vote.", null, null);
        }
        MusicRepository.Feature feature = repo().feature(key);
        if (feature == null) return new VoteResult("  This song drop no longer exists.", null, null);
        if (feature.settled()) return new VoteResult("  Voting on this drop has closed. Catch the next Song of the Day!", null, null);
        MusicRepository.Song song = repo().songById(feature.songId());
        if (song == null) return new VoteResult("  That song was removed from the pool.", null, null);
        if (song.isMemberPick() && song.addedBy().equals(userId)) {
            return new VoteResult("You added this one, so you can't vote on it.", null, null);
        }
        repo().upsertVote(key, userId, song.songId(), vote);
        MusicRepository.Tally tally = repo().featureTally(key);
        refreshButtons(jda, feature, song, tally, false);
        String label = vote == MusicRepository.VOTE_FIRE ? "loved it" : vote == MusicRepository.VOTE_LIKE ? "liked it" : "not for you";
        return new VoteResult(null, "Got it, " + label + ". You can change your vote until the next song.", tally);
    }

    /** A listen from the 🎧 button or the website: streak, Sparks, vinyl and streak roles ({@code guild} may be null). */
    static ListenResult listen(Guild guild, String key, String userId) {
        MusicRepository.Feature feature = repo().feature(key);
        if (feature == null || System.currentTimeMillis() - feature.postedAt() > FEATURE_LIFETIME_MS) {
            return new ListenResult("  This drop has ended. Catch today's Song of the Day instead!", null, false, 0, 0, 0);
        }
        LocalDate today = todayUtc();
        if (!repo().recordListen(key, userId, today.toString())) {
            return new ListenResult(null, "You've already marked this one as listened.", true, 0, 0, 0);
        }

        MusicRepository.Stats stats = repo().stats(userId);
        int streak;
        if (today.toString().equals(stats.lastListenDate())) {
            streak = stats.streak(); // bonus drop on the same day
        } else if (today.minusDays(1).toString().equals(stats.lastListenDate())) {
            streak = stats.streak() + 1;
        } else {
            streak = 1;
        }
        int best = Math.max(stats.bestStreak(), streak);
        boolean newDay = !today.toString().equals(stats.lastListenDate());
        repo().saveStreak(userId, streak, best, today.toString());

        int sparks = 1 + (newDay && streak % 7 == 0 ? 10 : 0);
        db().addSparks(userId, sparks);

        int copies = repo().addVinyl(userId, feature.songId());
        MusicRepository.Song song = repo().songById(feature.songId());
        String rarity = rarityOf(repo().songTally(feature.songId()));

        if (newDay && guild != null) grantStreakRoles(guild, userId, streak);

        StringBuilder msg = new StringBuilder("Marked as listened (+" + sparks + " Spark" + (sparks == 1 ? "" : "s") + ").\n");
        msg.append("Streak: ").append(streak).append(" day").append(streak == 1 ? "" : "s").append(" (best ").append(best).append(")\n");
        if (newDay && streak % 7 == 0) msg.append(streak).append(" days in a row, nice. That's a 10 Spark bonus.\n");
        if (song != null) {
            msg.append(copies > 1 ? "You already had this vinyl, now you've got " + copies + " copies."
                    : "Added **" + song.displayTitle() + "** (" + rarity + ") to your vinyls.").append("\n");
        }
        msg.append("-# /music vinyls to see your collection");
        return new ListenResult(null, msg.toString(), false, streak, best, sparks);
    }

    // ================================================================ radio club (ping role)

    /** The Radio Club ping role, or null while bot_state music_ping_role isn't a role of this guild. */
    static Role radioRole(Guild guild) {
        if (guild == null) return null;
        String id = db().getBotState(PING_ROLE_STATE);
        if (id == null || !id.matches("\\d{17,20}")) return null;
        return guild.getRoleById(id);
    }

    /** Gives ({@code on = true}), takes away ({@code false}) or toggles ({@code null}) the Radio Club role. Blocking. */
    static NotifyResult setRadioClub(Guild guild, String userId, Boolean on) {
        Role role = radioRole(guild);
        if (role == null) return new NotifyResult("The Radio Club role isn't set up yet.", null, false);
        Member member;
        try {
            member = guild.retrieveMemberById(userId).complete();
        } catch (ErrorResponseException e) {
            return new NotifyResult("You need to be in the AMORA server for that.", null, false);
        }
        boolean has = member.getRoles().contains(role);
        boolean want = on == null ? !has : on;
        if (want != has) {
            try {
                (want ? guild.addRoleToMember(member, role) : guild.removeRoleFromMember(member, role))
                        .reason("AMORA Radio notifications").complete();
            } catch (PermissionException | ErrorResponseException e) {
                return new NotifyResult("AM0RA can't hand out the Radio Club role right now (it has to sit below AM0RA's own role).", null, has);
            }
        }
        return new NotifyResult(null, want ? "You'll get a ping when a new song drops." : "No more pings from AMORA Radio.", want);
    }

    /** Returns the Radio Club role: the one AM0RA remembers, else a "Radio Club" role staff already made (and decorated)
     *  in the server, else a new one (mentionable, pink, no permissions). Blocking. */
    static synchronized PingRole ensureRadioRole(Guild guild) {
        Role existing = radioRole(guild);
        if (existing != null) return new PingRole(existing, false);
        Role made = guild.getRoles().stream()
                .filter(r -> !r.isManaged() && r.getName().toLowerCase(java.util.Locale.ROOT).contains("radio club"))
                .findFirst().orElse(null);
        if (made != null) {
            db().setBotState(PING_ROLE_STATE, made.getId());
            return new PingRole(made, false);
        }
        Role role = guild.createRole().setName(PING_ROLE_NAME).setColor(PINK).setMentionable(true).setPermissions(0L)
                .reason("AMORA Radio ping role").complete();
        db().setBotState(PING_ROLE_STATE, role.getId());
        return new PingRole(role, true);
    }

    private static void grantStreakRoles(Guild guild, String userId, int streak) {
        long refreshUntil = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(2);
        grantTimedRole(guild, userId, streak >= STREAK_ROLE_DAYS ? STREAK_ROLE_ID : null, refreshUntil);
        grantTimedRole(guild, userId, streak >= STREAK_ELITE_DAYS ? STREAK_ELITE_ROLE_ID : null, refreshUntil);
    }

    /** Adds the role and (re)schedules its removal; a lapsed streak lets RoleManager expire it. */
    static void grantTimedRole(Guild guild, String userId, String roleId, long expiresAt) {
        if (roleId == null) return;
        Role role = guild.getRoleById(roleId);
        if (role == null) return;
        guild.retrieveMemberById(userId).queue(member -> {
            if (!member.getRoles().contains(role)) guild.addRoleToMember(member, role).queue(s -> {}, e -> {});
            db().scheduleRoleRemoval(userId, roleId, expiresAt);
        }, err -> {});
    }

    static String rarityOf(MusicRepository.Tally t) {
        if (t.total() < 3) return "Common";
        double avg = t.average();
        if (avg >= 1.5) return "Legendary";
        if (avg >= 1.0) return "Epic";
        if (avg >= 0.5) return "Rare";
        return "Common";
    }

    private static int rarityRank(String rarity) {
        if (rarity.contains("Legendary")) return 3;
        if (rarity.contains("Epic")) return 2;
        if (rarity.contains("Rare")) return 1;
        return 0;
    }

    // ================================================================ settlement

    private static void settleExpiredFeatures(JDA jda) {
        settleBefore(jda, System.currentTimeMillis() - FEATURE_LIFETIME_MS);
    }

    private static void settleBefore(JDA jda, long postedBefore) {
        for (MusicRepository.Feature f : repo().unsettledFeaturesBefore(postedBefore)) settle(jda, f);
    }

    /** Closes voting and pays the curator; the result goes in the song's thread only if anyone voted. */
    private static void settle(JDA jda, MusicRepository.Feature feature) {
        if (!repo().markSettled(feature.featureKey())) return;
        MusicRepository.Song song = repo().songById(feature.songId());
        if (song == null) return;

        MusicRepository.Tally all = repo().featureTally(feature.featureKey());
        StringBuilder result = new StringBuilder("📻 Results for **" + song.displayTitle() + "**: "
                + all.fire() + " 🔥, " + all.like() + " 🙂, " + all.meh() + " 💤");

        if (song.isMemberPick()) {
            MusicRepository.Tally counted = repo().featureTallyExcluding(feature.featureKey(), song.addedBy());
            int reward = Math.min(40, 5 + 2 * counted.fire() + counted.like());
            int points = Math.max(0, counted.score()) + 3;
            db().addSparks(song.addedBy(), reward);
            repo().addCuratorPoints(song.addedBy(), points, 1);
            result.append("\n<@").append(song.addedBy()).append("> gets ").append(reward)
                    .append(" Sparks and ").append(points).append(" Curator Points for picking it.");
        }

        refreshButtons(jda, feature, song, all, true);
        if (all.total() > 0 && feature.threadId() != null) { // no sad "0 votes" posts
            ThreadChannel thread = jda.getThreadChannelById(feature.threadId());
            if (thread != null) thread.sendMessage(result.toString()).queue(s -> {}, e -> {});
        }
    }

    // ================================================================ thread replies

    private static void rememberThread(String threadId, String key) {
        if (THREAD_FEATURES.size() > 5000) THREAD_FEATURES.clear();
        THREAD_FEATURES.put(threadId, key);
    }

    static final String MIKU_BOT_ID = env("MIKU_BOT_ID");
    /** Reaction M.IKU adds to approve a reply: a unicode emoji, a custom emoji name, its ID, or "<:name:id>". */
    static final String MIKU_APPROVE_EMOJI = env("MIKU_MUSIC_APPROVE_EMOJI") == null ? "✅" : env("MIKU_MUSIC_APPROVE_EMOJI");

    private static boolean isApprovalEmoji(EmojiUnion emoji) {
        if (MIKU_APPROVE_EMOJI.equals(emoji.getFormatted()) || MIKU_APPROVE_EMOJI.equals(emoji.getName())) return true;
        return emoji.getType() == Emoji.Type.CUSTOM && MIKU_APPROVE_EMOJI.equals(emoji.asCustom().getId());
    }

    /**
     * Thread rewards are paid only when M.IKU approves a reply by reacting with {@link #MIKU_APPROVE_EMOJI}.
     * Reactions from anyone else, or on messages outside a Song of the Day thread, are ignored.
     */
    public static void onReaction(MessageReactionAddEvent event) {
        if (MIKU_BOT_ID == null || !MIKU_BOT_ID.equals(event.getUserId())) return;
        if (!isApprovalEmoji(event.getEmoji()) || !event.getChannelType().isThread()) return;
        ThreadChannel thread = event.getChannel().asThreadChannel();
        if (DAILY_CHANNEL_ID == null || !DAILY_CHANNEL_ID.equals(thread.getParentChannel().getId())) return;

        event.retrieveMessage().queue(message -> WORKERS.execute(() -> rewardApprovedReply(thread, message)), err -> {});
    }

    private static synchronized void rewardApprovedReply(ThreadChannel thread, Message message) {
        if (message.getAuthor().isBot()) return;
        String key = THREAD_FEATURES.get(thread.getId());
        if (key == null) {
            MusicRepository.Feature f = repo().featureByThread(thread.getId());
            key = f == null ? "" : f.featureKey();
            rememberThread(thread.getId(), key);
        }
        if (key.isEmpty()) return;

        MusicRepository.Feature feature = repo().feature(key);
        if (feature == null || feature.settled()) return;
        if (repo().countThreadRewards(key) >= THREAD_REWARD_SLOTS) return;
        String authorId = message.getAuthor().getId();
        if (!repo().claimThreadReward(key, authorId)) return;

        db().addSparks(authorId, THREAD_REWARD_SPARKS);
        message.addReaction(Emoji.fromUnicode("👍")).queue(s -> {}, e -> {});
    }

    // ================================================================ sponsorship

    public static String sponsor(String userId, int songId) {
        MusicRepository.Song song = repo().songById(songId);
        if (song == null || !song.active()) return "  That song ID is not in the active pool.";
        if (repo().songHasPendingSponsor(songId)) return "  That song is already sponsored and waiting in the queue.";

        MusicRepository.Sponsor last = repo().latestSponsorBy(userId);
        if (last != null && "pending".equals(last.status())) {
            return "  You already have a sponsored song waiting. One at a time!";
        }
        if (last != null && System.currentTimeMillis() - last.createdAt() < SPONSOR_COOLDOWN_MS) {
            long ready = (last.createdAt() + SPONSOR_COOLDOWN_MS) / 1000;
            return "  You can sponsor again <t:" + ready + ":R>.";
        }
        if (db().trySpendSparks(userId, SPONSOR_COST) < 0) {
            return "  Sponsoring costs **" + SPONSOR_COST + " Sparks**.";
        }
        MusicRepository.Sponsor created = repo().insertSponsor(songId, userId, SPONSOR_COST);
        if (created == null) {
            db().addSparks(userId, SPONSOR_COST);
            return "  Could not save your sponsorship. You were refunded.";
        }
        int position = 0;
        for (MusicRepository.Sponsor s : repo().pendingSponsors()) {
            position++;
            if (s.id() == created.id()) break;
        }
        return "Done! **" + song.displayTitle() + "** by " + song.displayArtist() + " is #" + position
                + " in line for Song of the Day. (-" + SPONSOR_COST + " Sparks)";
    }

    /** Refunds pending sponsorships of a song that is leaving the pool. */
    public static void refundSponsors(int songId) {
        for (MusicRepository.Sponsor s : repo().pendingSponsorsForSong(songId)) {
            if (repo().closeSponsor(s.id(), "refunded", null)) db().addSparks(s.userId(), s.cost());
        }
    }

    // ================================================================ vinyls

    public static String openCrate(String userId) {
        if (repo().countFeaturedSongs() == 0) return "  No songs have been featured yet, so the crate is empty.";
        if (db().trySpendSparks(userId, CRATE_COST) < 0) return "  A vinyl crate costs **" + CRATE_COST + " Sparks**.";
        MusicRepository.Song song = repo().randomFeaturedSong();
        if (song == null) {
            db().addSparks(userId, CRATE_COST);
            return "  The crate was empty. You were refunded.";
        }
        int copies = repo().addVinyl(userId, song.songId());
        String rarity = rarityOf(repo().songTally(song.songId()));
        if (copies > 1) {
            db().addSparks(userId, CRATE_DUPLICATE_REFUND);
            return "You got **" + song.displayTitle() + "** (" + rarity + "), but you already had it, so here's "
                    + CRATE_DUPLICATE_REFUND + " Sparks back.";
        }
        return "You got **" + song.displayTitle() + "** by " + song.displayArtist() + " (" + rarity + ").";
    }

    public static EmbedBuilder vinylCollection(User user) {
        List<MusicRepository.Vinyl> vinyls = repo().vinyls(user.getId());
        int featured = repo().countFeaturedSongs();
        Map<Integer, MusicRepository.Tally> tallies = repo().songTallies();

        record Entry(String line, int rank) {
        }
        List<Entry> entries = new ArrayList<>();
        for (MusicRepository.Vinyl v : vinyls) {
            MusicRepository.Song s = repo().songById(v.songId());
            if (s == null) continue;
            String rarity = rarityOf(tallies.getOrDefault(v.songId(), new MusicRepository.Tally(0, 0, 0)));
            entries.add(new Entry(rarity + " · **" + SongMetadata.truncate(s.displayTitle(), 40) + "** - "
                    + SongMetadata.truncate(s.displayArtist(), 24) + (v.copies() > 1 ? " x" + v.copies() : ""), rarityRank(rarity)));
        }
        entries.sort(Comparator.comparingInt(Entry::rank).reversed());

        StringBuilder desc = new StringBuilder();
        if (entries.isEmpty()) {
            desc.append("Nothing here yet. Hit **Listened** on the Song of the Day, or try `/music crate`.");
        } else {
            int shown = 0;
            for (Entry e : entries) {
                if (desc.length() > 3600 || shown >= 25) {
                    desc.append("\n…and ").append(entries.size() - shown).append(" more");
                    break;
                }
                desc.append(e.line()).append("\n");
                shown++;
            }
        }
        return new EmbedBuilder()
                .setColor(PINK)
                .setTitle(user.getEffectiveName() + "'s vinyls")
                .setDescription(desc.toString())
                .addField("Collection", "`" + entries.size() + " / " + featured + "` featured songs", true)
                .setThumbnail(user.getEffectiveAvatarUrl())
                .setFooter("Rarity follows how the community rated each song", null);
    }

    // ================================================================ stats, profile, twin

    public static String profileField(String userId) {
        MusicRepository.Stats s = repo().stats(userId);
        int added = repo().songsAddedBy(userId).size();
        int vinyls = repo().vinyls(userId).size();
        return "**Songs Added:** `" + added + "` · **Featured:** `" + s.songsFeatured() + "`\n"
                + "**Curator Points:** `" + s.curatorPoints() + "`\n"
                + "**Listening Streak:** `" + s.streak() + "` (best `" + s.bestStreak() + "`)\n"
                + "**Vinyls:** `" + vinyls + "` · **Music Game Wins:** `" + s.gameWins() + "`";
    }

    public static EmbedBuilder statsEmbed(User user) {
        MusicRepository.Stats s = repo().stats(user.getId());
        List<MusicRepository.Song> added = repo().songsAddedBy(user.getId());
        Map<Integer, MusicRepository.Tally> tallies = repo().songTallies();

        MusicRepository.Song bestSong = null;
        int bestScore = Integer.MIN_VALUE;
        for (MusicRepository.Song song : added) {
            MusicRepository.Tally t = tallies.get(song.songId());
            if (t != null && t.score() > bestScore) {
                bestScore = t.score();
                bestSong = song;
            }
        }
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(PINK)
                .setTitle(user.getEffectiveName() + "'s music stats")
                .setDescription(profileField(user.getId()))
                .addField("Higher or Lower best", "`" + s.hlBest() + "` in a row", true)
                .setThumbnail(user.getEffectiveAvatarUrl());
        if (bestSong != null) {
            eb.addField("Best-rated pick", "**" + bestSong.displayTitle() + "** - " + bestSong.displayArtist()
                    + " (score " + bestScore + ")", false);
        }
        return eb;
    }

    /** Taste similarity in [0, 100] from shared song votes, or -1 with fewer than 3 shared songs. */
    static int similarity(Map<Integer, Double> a, Map<Integer, Double> b) {
        int shared = 0;
        double diff = 0;
        for (Map.Entry<Integer, Double> e : a.entrySet()) {
            Double other = b.get(e.getKey());
            if (other == null) continue;
            shared++;
            diff += Math.abs(e.getValue() - other);
        }
        if (shared < 3) return -1;
        return (int) Math.round(100 * (1 - (diff / shared) / 3.0));
    }

    private static Map<String, Map<Integer, Double>> tasteProfiles() {
        Map<String, Map<Integer, double[]>> sums = new HashMap<>();
        for (MusicRepository.VoteRow v : repo().allVotes()) {
            double[] acc = sums.computeIfAbsent(v.userId(), k -> new HashMap<>()).computeIfAbsent(v.songId(), k -> new double[2]);
            acc[0] += v.vote();
            acc[1]++;
        }
        Map<String, Map<Integer, Double>> out = new HashMap<>();
        sums.forEach((user, songs) -> {
            Map<Integer, Double> avg = new HashMap<>();
            songs.forEach((song, acc) -> avg.put(song, acc[0] / acc[1]));
            out.put(user, avg);
        });
        return out;
    }

    public static String twin(String userId, String otherId) {
        Map<String, Map<Integer, Double>> profiles = tasteProfiles();
        Map<Integer, Double> mine = profiles.get(userId);
        if (mine == null || mine.size() < 3) {
            return "  Rate at least **3** Songs of the Day first so I can read your taste!";
        }
        if (otherId != null) {
            Map<Integer, Double> theirs = profiles.get(otherId);
            int sim = theirs == null ? -1 : similarity(mine, theirs);
            if (sim < 0) return "You two need at least 3 rated songs in common first.";
            return "<@" + userId + "> and <@" + otherId + "> have a **" + sim + "%** music match. " + matchFlavor(sim);
        }
        String bestUser = null;
        int best = -1;
        for (Map.Entry<String, Map<Integer, Double>> e : profiles.entrySet()) {
            if (e.getKey().equals(userId)) continue;
            int sim = similarity(mine, e.getValue());
            if (sim > best) {
                best = sim;
                bestUser = e.getKey();
            }
        }
        if (bestUser == null || best < 0) return "Nobody has rated 3 of the same songs as you yet.";
        return "Your closest music match is <@" + bestUser + "> at **" + best + "%**. " + matchFlavor(best);
    }

    private static String matchFlavor(int sim) {
        if (sim >= 90) return "Basically the same playlist.";
        if (sim >= 75) return "Pretty similar taste.";
        if (sim >= 50) return "Some overlap, some arguments.";
        return "Not much in common, honestly.";
    }

    // ================================================================ monthly recap

    /** Posts the recap card for a month into the daily song channel. */
    public static boolean postRecap(JDA jda, YearMonth month) {
        if (DAILY_CHANNEL_ID == null) return false;
        TextChannel channel = jda.getTextChannelById(DAILY_CHANNEL_ID);
        if (channel == null) return false;
        Recap recap = buildRecap(jda, month);
        try {
            channel.sendMessageEmbeds(recap.embed.build())
                    .addFiles(FileUpload.fromData(recap.card, "music_recap.png"))
                    .complete();
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    record Recap(EmbedBuilder embed, byte[] card) {
    }

    static Recap buildRecap(JDA jda, YearMonth month) {
        long from = month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        long to = month.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        List<MusicRepository.Feature> features = repo().featuresPostedBetween(from, to);

        Map<Integer, int[]> songTotals = new LinkedHashMap<>(); // songId -> [score, votes]
        Map<String, Integer> curatorScores = new HashMap<>();
        for (MusicRepository.Feature f : features) {
            MusicRepository.Tally t = repo().featureTally(f.featureKey());
            int[] acc = songTotals.computeIfAbsent(f.songId(), k -> new int[2]);
            acc[0] += t.score();
            acc[1] += t.total();
            MusicRepository.Song s = repo().songById(f.songId());
            if (s != null && s.isMemberPick()) curatorScores.merge(s.addedBy(), t.score(), Integer::sum);
        }
        List<Map.Entry<Integer, int[]>> ranked = new ArrayList<>(songTotals.entrySet());
        ranked.removeIf(e -> e.getValue()[1] == 0);
        ranked.sort((a, b) -> a.getValue()[0] != b.getValue()[0]
                ? Integer.compare(b.getValue()[0], a.getValue()[0])
                : Integer.compare(b.getValue()[1], a.getValue()[1]));

        List<MusicArt.RecapLine> topLines = new ArrayList<>();
        StringBuilder topText = new StringBuilder();
        MusicRepository.Song hero = null;
        for (int i = 0; i < ranked.size() && i < 5; i++) {
            MusicRepository.Song s = repo().songById(ranked.get(i).getKey());
            if (s == null) continue;
            if (hero == null) hero = s;
            int[] v = ranked.get(i).getValue();
            topLines.add(new MusicArt.RecapLine(s.displayTitle(), s.displayArtist() + " · score " + v[0] + " · " + v[1] + " votes"));
            topText.append("`#").append(i + 1).append("` **").append(s.displayTitle()).append("** - ").append(s.displayArtist())
                    .append(" (score ").append(v[0]).append(")\n");
        }

        String topCurator = curatorScores.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);

        String fromDate = month.atDay(1).toString();
        String toDate = month.atEndOfMonth().toString();
        String streakUser = null;
        int streakLen = 0;
        String prevUser = null;
        LocalDate prevDate = null;
        int run = 0;
        for (MusicRepository.ListenRow row : repo().listensBetweenDates(fromDate, toDate)) {
            LocalDate d = LocalDate.parse(row.date());
            run = row.userId().equals(prevUser) && prevDate != null && prevDate.plusDays(1).equals(d) ? run + 1 : 1;
            if (run > streakLen) {
                streakLen = run;
                streakUser = row.userId();
            }
            prevUser = row.userId();
            prevDate = d;
        }

        int votes = repo().countVotesBetween(from, to);
        int listens = repo().countListensBetweenDates(fromDate, toDate);

        List<MusicArt.RecapLine> highlights = List.of(
                new MusicArt.RecapLine("Top Curator", topCurator == null ? "-" : userName(jda, topCurator)),
                new MusicArt.RecapLine("Longest Streak", streakUser == null ? "-" : userName(jda, streakUser) + " · " + streakLen + "d"),
                new MusicArt.RecapLine("Votes Cast", String.valueOf(votes)),
                new MusicArt.RecapLine("Listens", String.valueOf(listens)));

        BufferedImage heroArt = hero == null ? null : MusicArt.artwork(hero.link());
        String period = month.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " " + month.getYear();
        byte[] card = MusicArt.recapCard("Monthly Music Recap", period, topLines, highlights, heroArt);

        EmbedBuilder embed = new EmbedBuilder()
                .setColor(PINK)
                .setTitle("Music recap: " + period)
                .setDescription(topText.length() == 0 ? "_No rated songs this month._" : topText.toString())
                .addField("Top curator", topCurator == null ? "-" : "<@" + topCurator + ">", true)
                .addField("Longest streak", streakUser == null ? "-" : "<@" + streakUser + ">, " + streakLen + " days", true)
                .addField("This month", features.size() + " songs, " + votes + " votes, " + listens + " listens", false)
                .setImage("attachment://music_recap.png")
                .setFooter("AMORA Music • " + Instant.ofEpochMilli(to - 1).atZone(ZoneOffset.UTC).toLocalDate(), null);
        return new Recap(embed, card);
    }

    static String userName(JDA jda, String userId) {
        try {
            User u = jda.retrieveUserById(userId).complete();
            return u.getEffectiveName();
        } catch (Exception e) {
            return "Unknown";
        }
    }

    static boolean isStaff(Member member, String rawRoleIds) {
        if (member == null) return false;
        if (member.hasPermission(net.dv8tion.jda.api.Permission.ADMINISTRATOR)) return true;
        if (rawRoleIds == null || rawRoleIds.isBlank()) return false;
        Set<String> allowed = Set.of(rawRoleIds.replace(" ", "").split(","));
        return member.getRoles().stream().anyMatch(r -> allowed.contains(r.getId()));
    }
}
