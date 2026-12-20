/*
 * Copyright 2016 John Grosh <john.a.grosh@gmail.com>.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jagrosh.jmusicbot.audio;

import com.jagrosh.jmusicbot.playlist.PlaylistLoader.Playlist;
import com.jagrosh.jmusicbot.queue.AbstractQueue;
import com.jagrosh.jmusicbot.settings.QueueType;
import com.jagrosh.jmusicbot.utils.TimeUtil;
import com.jagrosh.jmusicbot.settings.RepeatMode;
import com.sedmelluq.discord.lavaplayer.filter.equalizer.EqualizerFactory;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import com.jagrosh.jmusicbot.settings.Settings;
import com.jagrosh.jmusicbot.utils.FormatUtil;
import java.awt.Color;
import java.nio.ByteBuffer;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.slf4j.LoggerFactory;

/**
 *
 * @author John Grosh <john.a.grosh@gmail.com>
 */
public class AudioHandler extends AudioEventAdapter implements AudioSendHandler 
{
    public final static String PLAY_EMOJI  = "\u25B6"; // ▶
    public final static String PAUSE_EMOJI = "\u23F8"; // ⏸
    public final static String STOP_EMOJI  = "\u23F9"; // ⏹


    private final List<AudioTrack> defaultQueue = new LinkedList<>();
    private final Set<String> votes = new HashSet<>();
    
    private final PlayerManager manager;
    private final AudioPlayer audioPlayer;
    private final long guildId;
    private final EqualizerFactory equalizer = new EqualizerFactory();

    private AudioFrame lastFrame;
    private AbstractQueue<QueuedTrack> queue;

    protected AudioHandler(PlayerManager manager, Guild guild, AudioPlayer player)
    {
        this.manager = manager;
        this.audioPlayer = player;
        this.guildId = guild.getIdLong();

        this.setQueueType(manager.getBot().getSettingsManager().getSettings(guildId).getQueueType());
    }

    public void setQueueType(QueueType type)
    {
        queue = type.createInstance(queue);
    }

    public int addTrackToFront(QueuedTrack qtrack)
    {
        if(audioPlayer.getPlayingTrack()==null)
        {
            audioPlayer.playTrack(qtrack.getTrack());
            return -1;
        }
        else
        {
            queue.addAt(0, qtrack);
            return 0;
        }
    }
    
    public int addTrack(QueuedTrack qtrack)
    {
        if(audioPlayer.getPlayingTrack()==null)
        {
            audioPlayer.playTrack(qtrack.getTrack());
            return -1;
        }
        else
            return queue.add(qtrack);
    }
    
    public AbstractQueue<QueuedTrack> getQueue()
    {
        return queue;
    }
    
    public void stopAndClear()
    {
        queue.clear();
        defaultQueue.clear();
        audioPlayer.stopTrack();
        //current = null;
    }

    public void skipTrack()
    {
        if(queue.isEmpty())
        {
            if(!playFromDefault())
            {
                manager.getBot().getNowplayingHandler().onTrackUpdate(null);
                if(!manager.getBot().getConfig().getStay())
                    manager.getBot().closeAudioConnection(guildId);
                audioPlayer.setPaused(false);
                audioPlayer.stopTrack();
            }
        }
        else
        {
            QueuedTrack qt = queue.pull();
            audioPlayer.playTrack(qt.getTrack());
        }
    }
    
    public boolean isMusicPlaying(JDA jda)
    {
        return guild(jda).getSelfMember().getVoiceState().inAudioChannel() && audioPlayer.getPlayingTrack()!=null;
    }
    
    public Set<String> getVotes()
    {
        return votes;
    }
    
    public AudioPlayer getPlayer()
    {
        return audioPlayer;
    }

    /**
     * Sets this server's volume (0-300). Up to 100 is the player's own volume;
     * above 100 the player stays at 100 and this server's own equalizer adds gain.
     * The equalizer is only attached while boosting, so normal playback skips it.
     */
    public void applyVolume(int logicalVolume)
    {
        audioPlayer.setVolume(Math.min(logicalVolume, 100));
        if(logicalVolume > 100)
        {
            float gain = Math.min((logicalVolume - 100) / 200.0f * 0.25f, 0.25f);
            for(int band = 0; band < 15; band++) // lavaplayer's equalizer has 15 bands
                equalizer.setGain(band, gain);
            audioPlayer.setFilterFactory(equalizer);
        }
        else
            audioPlayer.setFilterFactory(null);
    }
    
    public RequestMetadata getRequestMetadata()
    {
        if(audioPlayer.getPlayingTrack() == null)
            return RequestMetadata.EMPTY;
        RequestMetadata rm = audioPlayer.getPlayingTrack().getUserData(RequestMetadata.class);
        return rm == null ? RequestMetadata.EMPTY : rm;
    }
    
    public boolean playFromDefault()
    {
        if(!defaultQueue.isEmpty())
        {
            audioPlayer.playTrack(defaultQueue.remove(0));
            return true;
        }
        Settings settings = manager.getBot().getSettingsManager().getSettings(guildId);
        if(settings==null || settings.getDefaultPlaylist()==null)
            return false;
        
        Playlist pl = manager.getBot().getPlaylistLoader().getPlaylist(settings.getDefaultPlaylist());
        if(pl==null || pl.getItems().isEmpty())
            return false;
        pl.loadTracks(manager, (at) -> 
        {
            if(audioPlayer.getPlayingTrack()==null)
                audioPlayer.playTrack(at);
            else
                defaultQueue.add(at);
        }, () -> 
        {
            if(pl.getTracks().isEmpty() && !manager.getBot().getConfig().getStay())
                manager.getBot().closeAudioConnection(guildId);
        });
        return true;
    }
    
    // Audio Events
    @Override
    public void onTrackEnd(AudioPlayer player, AudioTrack track, AudioTrackEndReason endReason) 
    {
        RepeatMode repeatMode = manager.getBot().getSettingsManager().getSettings(guildId).getRepeatMode();
        // if the track ended normally, and we're in repeat mode, re-add it to the queue
        if(endReason==AudioTrackEndReason.FINISHED && repeatMode != RepeatMode.OFF)
        {
            QueuedTrack clone = new QueuedTrack(track.makeClone(), track.getUserData(RequestMetadata.class));
            if(repeatMode == RepeatMode.ALL)
                queue.add(clone);
            else
                queue.addAt(0, clone);
        }
        
        if(endReason.mayStartNext)
        {
            if(queue.isEmpty())
            {
                if(!playFromDefault())
                {
                    manager.getBot().getNowplayingHandler().onTrackUpdate(null);
                    if(!manager.getBot().getConfig().getStay())
                        manager.getBot().closeAudioConnection(guildId);
                    // unpause, in the case when the player was paused and the track has been skipped.
                    // this is to prevent the player being paused next time it's being used.
                    player.setPaused(false);
                }
            }
            else
            {
                QueuedTrack qt = queue.pull();
                player.playTrack(qt.getTrack());
            }
        }
    }

    @Override
    public void onTrackException(AudioPlayer player, AudioTrack track, FriendlyException exception) {
        LoggerFactory.getLogger("AudioHandler").error("Track " + track.getIdentifier() + " has failed to play", exception);
        // Tell the channel, so a skipped song isn't a mystery. onTrackEnd moves on to the next one.
        try
        {
            Guild guild = guild(manager.getBot().getJDA());
            if(guild == null)
                return;
            TextChannel tc = manager.getBot().getNowplayingHandler().getPanelChannel(guild);
            if(tc == null)
                tc = manager.getBot().getSettingsManager().getSettings(guildId).getTextChannel(guild);
            if(tc == null || !tc.canTalk())
                return;
            String reason = exception.getMessage() == null || exception.getMessage().isBlank()
                    ? "unknown error" : exception.getMessage();
            tc.sendMessage(FormatUtil.filter(manager.getBot().getConfig().getWarning()
                    + " Couldn't play **" + track.getInfo().title + "**: " + reason + ", skipping."))
                    .queue(m -> {}, t -> {});
        }
        catch(Exception e)
        {
            LoggerFactory.getLogger("AudioHandler").warn("Couldn't announce failed track", e);
        }
    }

    @Override
    public void onTrackStart(AudioPlayer player, AudioTrack track) 
    {
        votes.clear();
        manager.getBot().getNowplayingHandler().onTrackUpdate(track);
    }

    
    // Formatting
    /**
     * Builds the interactive control button row for the player panel.
     * Uses the guild ID in each button's custom ID so the Listener can route
     * interactions back to the correct guild without storing per-message state.
     */
    public static ActionRow buildPlayerControls(long guildId, boolean isPaused, RepeatMode repeatMode)
    {
        String gid = String.valueOf(guildId);
        String repeatEmoji = repeatMode == RepeatMode.SINGLE ? "\uD83D\uDD02" : "\uD83D\uDD01"; // 🔂 / 🔁
        String repeatLabel = repeatMode == RepeatMode.OFF ? "Repeat: Off"
                : repeatMode == RepeatMode.ALL ? "Repeat: All" : "Repeat: One";
        Button pauseBtn = isPaused
                ? Button.success("panel:pauseresume:" + gid, PLAY_EMOJI + " Resume")
                : Button.secondary("panel:pauseresume:" + gid, PAUSE_EMOJI + " Pause");
        return ActionRow.of(
                pauseBtn,
                Button.primary("panel:skip:" + gid, "\u23ED Skip"),        // ⏭
                Button.danger("panel:stop:" + gid, STOP_EMOJI + " Stop"),
                Button.secondary("panel:shuffle:" + gid, "\uD83D\uDD00 Shuffle"), // 🔀
                Button.secondary("panel:repeat:" + gid, repeatEmoji + " " + repeatLabel)
        );
    }

    public MessageCreateData getNowPlaying(JDA jda)
    {
        if(isMusicPlaying(jda))
        {
            Guild guild = guild(jda);
            AudioTrack track = audioPlayer.getPlayingTrack();
            MessageCreateBuilder mb = new MessageCreateBuilder();
            mb.setContent(FormatUtil.filter(manager.getBot().getConfig().getSuccess()+" **Now Playing in "+guild.getSelfMember().getVoiceState().getChannel().getAsMention()+"...**"));
            EmbedBuilder eb = new EmbedBuilder();
            Color sourceColor = sourceColor(track);
            eb.setColor(sourceColor != null ? sourceColor : guild.getSelfMember().getColors().getPrimary());
            RequestMetadata rm = getRequestMetadata();
            if(rm.getOwner() != 0L)
            {
                User u = guild.getJDA().getUserById(rm.user.id);
                if(u==null)
                    eb.setAuthor(FormatUtil.formatUsername(rm.user), null, rm.user.avatar);
                else
                    eb.setAuthor(FormatUtil.formatUsername(u), null, u.getEffectiveAvatarUrl());
            }

            try 
            {
                eb.setTitle(track.getInfo().title, track.getInfo().uri);
            }
            catch(Exception e) 
            {
                eb.setTitle(track.getInfo().title);
            }

            String artworkUrl = track.getInfo().artworkUrl;
            if(artworkUrl != null && !artworkUrl.isBlank())
            {
                if(manager.getBot().getConfig().useNPImages())
                    eb.setImage(artworkUrl);   // large full-width, no auto-refresh
                else
                    eb.setThumbnail(artworkUrl); // small corner, compatible with 5-sec refresh
            }
            
            if(track.getInfo().author != null && !track.getInfo().author.isEmpty())
                eb.setFooter("Source: " + track.getInfo().author, null);

            StringBuilder desc = new StringBuilder();
            if(track.getInfo().isStream)
            {
                // A stream has no length, so a progress bar would sit at the start forever.
                desc.append(getStatusEmoji()).append(" \uD83D\uDD34 **LIVE** `[") // 🔴
                    .append(TimeUtil.formatTime(track.getPosition())).append("]` ");
            }
            else
            {
                double progress = (double)track.getPosition()/track.getDuration();
                desc.append(getStatusEmoji()).append(" ").append(FormatUtil.progressBar(progress))
                    .append(" `[").append(TimeUtil.formatTime(track.getPosition())).append("/")
                    .append(TimeUtil.formatTime(track.getDuration())).append("]` ");
            }
            desc.append(FormatUtil.volumeIcon(audioPlayer.getVolume()));

            try
            {
                // Copy first: commands can change the queue on another thread while we read it.
                List<QueuedTrack> upcoming = new ArrayList<>(queue.getList());
                if(!upcoming.isEmpty())
                {
                    AudioTrack next = upcoming.get(0).getTrack();
                    StringBuilder up = new StringBuilder("\n\n**Up next:** ").append(shorten(next.getInfo().title, 80));
                    if(!next.getInfo().isStream)
                        up.append(" `[").append(TimeUtil.formatTime(next.getDuration())).append("]`");
                    desc.append(up).append("\n").append(queueSummary(upcoming));
                }
            }
            catch(RuntimeException e)
            {
                // The queue changed mid-copy: leave "Up next" out this time, the next refresh has it.
            }
            eb.setDescription(desc.toString());

            RepeatMode repeatMode = manager.getBot().getSettingsManager().getSettings(guildId).getRepeatMode();
            mb.addComponents(buildPlayerControls(guildId, audioPlayer.isPaused(), repeatMode));
            
            return mb.setEmbeds(eb.build()).build();
        }
        else return null;
    }
    
    public MessageCreateData getNoMusicPlaying(JDA jda)
    {
        Guild guild = guild(jda);
        return new MessageCreateBuilder()
                .setContent(FormatUtil.filter(manager.getBot().getConfig().getSuccess()+" **Now Playing...**"))
                .setEmbeds(new EmbedBuilder()
                .setTitle("No music playing")
                .setDescription(STOP_EMOJI+" "+FormatUtil.progressBar(-1)+" "+FormatUtil.volumeIcon(audioPlayer.getVolume()))
                .setColor(guild.getSelfMember().getColors().getPrimary())
                .build()).build();
    }

    /** Embed colour for the track's source, or null to use the bot's role colour. */
    private static Color sourceColor(AudioTrack track)
    {
        if(track.getSourceManager() == null)
            return null;
        switch(track.getSourceManager().getSourceName())
        {
            case "youtube":    return new Color(0xFF0033);
            case "soundcloud": return new Color(0xFF5500);
            case "spotify":    return new Color(0x1DB954);
            case "bandcamp":   return new Color(0x1DA0C3);
            case "twitch":     return new Color(0x9146FF);
            case "vimeo":      return new Color(0x1AB7EA);
            default:           return null;
        }
    }

    /** "3 songs in queue · 12:34 total" (live streams have no length, so they are counted apart). */
    private static String queueSummary(List<QueuedTrack> upcoming)
    {
        long total = 0;
        int streams = 0;
        for(QueuedTrack qt : upcoming)
        {
            if(qt.getTrack().getInfo().isStream)
                streams++;
            else
                total += qt.getTrack().getDuration();
        }
        int n = upcoming.size();
        StringBuilder sb = new StringBuilder("*").append(n).append(n == 1 ? " song" : " songs").append(" in queue");
        if(n > streams)
            sb.append(" \u00B7 ").append(TimeUtil.formatTime(total)).append(" total"); // ·
        if(streams > 0)
            sb.append(" \u00B7 ").append(streams).append(" live");
        return sb.append("*").toString();
    }

    private static String shorten(String s, int max)
    {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max - 1) + "\u2026"; // …
    }

    public String getStatusEmoji()
    {
        return audioPlayer.isPaused() ? PAUSE_EMOJI : PLAY_EMOJI;
    }
    
    @Override
    public boolean canProvide() 
    {
        lastFrame = audioPlayer.provide();
        return lastFrame != null;
    }

    @Override
    public ByteBuffer provide20MsAudio() 
    {
        return ByteBuffer.wrap(lastFrame.getData());
    }

    @Override
    public boolean isOpus() 
    {
        return true;
    }
    
    
    // Private methods
    private Guild guild(JDA jda)
    {
        return jda.getGuildById(guildId);
    }
}
