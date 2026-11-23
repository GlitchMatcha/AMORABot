package com.amore;

import java.awt.Color;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.ForumChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;

/**
 * A seller's commissions on / off: /commission in Discord and the switch on their shop page on the AMORA website
 * (DashboardQueue "amora_shop_commissions"). Saves the choice and opens or closes their Commission Studio thread in
 * the commission hall (COMMISSION_HALL_ID): the status embed turns 🟢 OPEN with the 📝 Request Commission button, or
 * 🔴 CLOSED without it; a seller without a studio gets one when they open.
 */
final class CommissionStudio {

    /** What to tell the seller: in Discord (markdown, mentions) and on the website (plain words). */
    record Outcome(String discord, String web) {}

    private static final Color OPEN = new Color(82, 255, 125);
    private static final Color CLOSED = new Color(255, 75, 75);

    private CommissionStudio() {}

    static String hallId() {
        String env = System.getenv("COMMISSION_HALL_ID");
        return env != null ? env : ChatListener.DEFAULT_COMMISSION_HALL_ID;
    }

    /** Turns the seller's commissions on or off; completes once their studio thread is sorted (or couldn't be made),
     *  or fails (database / Discord error) so the caller can still answer. */
    static CompletableFuture<Outcome> set(Guild guild, User seller, boolean on) {
        try {
            return apply(guild, seller, on);
        } catch (RuntimeException e) {
            e.printStackTrace();
            return CompletableFuture.failedFuture(e);
        }
    }

    private static CompletableFuture<Outcome> apply(Guild guild, User seller, boolean on) {
        DatabaseManager db = DatabaseManager.getInstance();
        String id = seller.getId();
        db.setCommissionsEnabled(id, on);
        String hallId = hallId();
        if (guild == null || hallId == null || hallId.isBlank()) {
            return done(on ? buttonOn() : buttonOff());
        }

        String[] saved = db.getCreatorCommissionThread(id);
        ThreadChannel studio = saved == null ? null : guild.getThreadChannelById(saved[0]);
        String statusMsgId = saved == null ? null : saved[1];
        boolean hasStatus = statusMsgId != null && !statusMsgId.isBlank();

        if (!on) {
            if (studio == null) return done(buttonOff());
            if (hasStatus) {
                studio.editMessageEmbedsById(statusMsgId, embed(db, seller, false, "thread"))
                        .setComponents(Collections.emptyList())
                        .queue(s -> {}, e -> {});
            }
            return done(new Outcome("✦ **Commissions Disabled.** Your Commission Studio thread (" + studio.getAsMention()
                    + ") has been updated to CLOSED.", "Commissions closed. Your Commission Studio thread in Discord now says CLOSED."));
        }

        if (studio != null) {
            if (studio.isArchived()) studio.getManager().setArchived(false).queue();
            if (hasStatus) {
                studio.editMessageEmbedsById(statusMsgId, embed(db, seller, true, "thread"))
                        .setActionRow(requestButton(id))
                        .queue(s -> {}, e -> {});
            }
            return done(new Outcome("✦ **Commissions Enabled!** Your Commission Studio thread is open: " + studio.getAsMention(),
                    "Commissions open! Your Commission Studio thread in Discord is open again."));
        }

        // no studio yet: a dedicated thread (or forum post) in the commission hall
        GuildChannel hall = guild.getGuildChannelById(hallId);
        String cleanName = seller.getName().replaceAll("[^a-zA-Z0-9_-]", "").toLowerCase();
        if (cleanName.isBlank()) cleanName = "creator";
        String threadTitle = "🎨・" + cleanName + "-commissions";
        CompletableFuture<Outcome> result = new CompletableFuture<>();

        if (hall instanceof TextChannel tc) {
            tc.createThreadChannel(threadTitle, false).queue(newThread -> {
                String welcomeGuide = "✨ **Welcome to your Commission Studio, " + seller.getAsMention() + "!** 🎨\n"
                        + "Post your pricing flyer, art/build/lyric examples, and commission Terms of Service (ToS) below.\n"
                        + "Buyers can review your rules and click the button below to start a commission!";
                newThread.sendMessage(welcomeGuide).queue();
                newThread.sendMessageEmbeds(embed(db, seller, true, "thread"))
                        .setActionRow(requestButton(id))
                        .queue(statusMsg -> db.saveCreatorCommissionThread(id, newThread.getId(), statusMsg.getId()));
                result.complete(new Outcome("✦ **Commissions Enabled!** A dedicated Commission Studio thread has been created for you in "
                        + tc.getAsMention() + ": " + newThread.getAsMention(),
                        "Commissions open! AM0RA made your Commission Studio thread in #" + tc.getName() + " on Discord."));
            }, err -> result.complete(new Outcome("✦ **Commissions Enabled!** (Note: Could not create thread in commission channel: "
                    + err.getMessage() + ")", "Commissions open! (AM0RA couldn't make your Commission Studio thread: " + err.getMessage() + ")")));
            return result;
        }
        if (hall instanceof ForumChannel fc) {
            fc.createForumPost(threadTitle, MessageCreateData.fromContent("✨ **Welcome to your Commission Studio, " + seller.getAsMention()
                    + "!**\nPost your pricing flyer, examples, and ToS below!")).queue(forumPost -> {
                ThreadChannel post = forumPost.getThreadChannel();
                post.sendMessageEmbeds(embed(db, seller, true, "post"))
                        .setActionRow(requestButton(id))
                        .queue(statusMsg -> db.saveCreatorCommissionThread(id, post.getId(), statusMsg.getId()));
                result.complete(new Outcome("✦ **Commissions Enabled!** A dedicated Commission Studio post has been created for you in "
                        + fc.getAsMention() + ": " + post.getAsMention(),
                        "Commissions open! AM0RA made your Commission Studio post in #" + fc.getName() + " on Discord."));
            }, err -> result.complete(new Outcome("✦ **Commissions Enabled!**",
                    "Commissions open! (AM0RA couldn't make your Commission Studio post: " + err.getMessage() + ")")));
            return result;
        }
        return done(buttonOn());
    }

    private static CompletableFuture<Outcome> done(Outcome outcome) {
        return CompletableFuture.completedFuture(outcome);
    }

    private static Outcome buttonOn() {
        return new Outcome("✦ **Commissions Enabled!** The `[ 📝 Request Commission ]` button will now appear on your shop drops.",
                "Commissions open! The 📝 Request Commission button now shows on your shop drops.");
    }

    private static Outcome buttonOff() {
        return new Outcome("✦ **Commissions Disabled.** Only the `[ Order >p< ]` button will appear on your shop drops.",
                "Commissions closed. Only the Order button shows on your shop drops now.");
    }

    private static Button requestButton(String sellerId) {
        return Button.primary("comm_start_" + sellerId, "📝 Request Commission");
    }

    /** The studio's status message; where = "thread" or "post" (a forum hall). */
    private static MessageEmbed embed(DatabaseManager db, User seller, boolean open, String where) {
        String mention = seller.getAsMention();
        return new EmbedBuilder()
                .setColor(open ? OPEN : CLOSED)
                .setTitle(open ? "✦ COMMISSION STUDIO: 🟢 OPEN ✦" : "✦ COMMISSION STUDIO: 🔴 CLOSED ✦")
                .setDescription("**Creator:** " + mention + "\n"
                        + "꒰ ⌾ ꒱ ✦ **Creator Rating:** " + db.getCreatorRatingString(seller.getId()) + "\n\n"
                        + (open ? "*(Please read " + mention + "'s rules and ToS in this " + where + " before ordering!)*"
                                : "*(Commissions are currently closed. Check back soon!)*"))
                .build();
    }
}
