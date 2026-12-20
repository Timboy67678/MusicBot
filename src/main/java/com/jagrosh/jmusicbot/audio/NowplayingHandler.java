/*
 * Copyright 2018 John Grosh <john.a.grosh@gmail.com>.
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

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.entities.Pair;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.dv8tion.jda.api.utils.messages.MessageEditData;

/**
 *
 * @author John Grosh (john.a.grosh@gmail.com)
 */
public class NowplayingHandler
{
    private static final Logger LOG = LoggerFactory.getLogger(NowplayingHandler.class);

    private final Bot bot;
    // Used from the update timer and from Discord's event threads, so it must be thread-safe.
    private final Map<Long,Pair<Long,Long>> lastNP; // guild -> channel,message

    // guild -> what the panel last showed, to skip edits that would change nothing
    private final Map<Long,String> lastSent = new ConcurrentHashMap<>();

    public NowplayingHandler(Bot bot)
    {
        this.bot = bot;
        this.lastNP = new ConcurrentHashMap<>();
    }
    
    public void init()
    {
        if(!bot.getConfig().useNPImages())
            bot.getThreadpool().scheduleWithFixedDelay(() -> updateAll(), 0, 5, TimeUnit.SECONDS);
    }
    
    public void setLastNPMessage(Message m)
    {
        lastNP.put(m.getGuild().getIdLong(), new Pair<>(m.getChannelIdLong(), m.getIdLong()));
        lastSent.remove(m.getGuild().getIdLong());
    }

    public void clearLastNPMessage(Guild guild)
    {
        lastNP.remove(guild.getIdLong());
        lastSent.remove(guild.getIdLong());
    }
    
    /** The channel of this server's now-playing panel, or null if it has none. */
    public TextChannel getPanelChannel(Guild guild)
    {
        Pair<Long,Long> pair = lastNP.get(guild.getIdLong());
        return pair == null ? null : guild.getTextChannelById(pair.getKey());
    }

    // Runs on a fixed-delay schedule: an exception escaping this method would cancel
    // the schedule for good and freeze every panel, so each server is handled in its own try.
    private void updateAll()
    {
        for(long guildId: lastNP.keySet())
        {
            try
            {
                updateOne(guildId);
            }
            catch(Exception e)
            {
                LOG.warn("Now-playing update failed for guild {}", guildId, e);
                lastNP.remove(guildId);
                lastSent.remove(guildId);
            }
        }
    }

    private void updateOne(long guildId)
    {
        Guild guild = bot.getJDA().getGuildById(guildId);
        Pair<Long,Long> pair = lastNP.get(guildId);
        if(guild==null || pair==null)
        {
            lastNP.remove(guildId);
            return;
        }
        TextChannel tc = guild.getTextChannelById(pair.getKey());
        AudioHandler handler = (AudioHandler)guild.getAudioManager().getSendingHandler();
        if(tc==null || handler==null)
        {
            lastNP.remove(guildId);
            return;
        }
        MessageCreateData msg = handler.getNowPlaying(bot.getJDA());
        if(msg==null)
        {
            msg = handler.getNoMusicPlaying(bot.getJDA());
            lastNP.remove(guildId, pair);
            lastSent.remove(guildId);
        }
        else
        {
            // Paused, or a stream whose clock we can't see change: don't send Discord an identical edit.
            String sig = signature(msg, handler.getPlayer().isPaused(),
                    bot.getSettingsManager().getSettings(guildId).getRepeatMode());
            if(sig.equals(lastSent.get(guildId)))
                return;
            lastSent.put(guildId, sig);
        }
        tc.editMessageById(pair.getValue(), MessageEditData.fromCreateData(msg)).queue(m->{}, t -> {
            lastNP.remove(guildId, pair);
            lastSent.remove(guildId);
        });
    }

    // What the panel shows: text and embed, plus the button states (pause, repeat) not in the embed.
    private static String signature(MessageCreateData msg, boolean paused, Object repeatMode)
    {
        StringBuilder sb = new StringBuilder(msg.getContent()).append('|').append(paused).append('|').append(repeatMode);
        msg.getEmbeds().forEach(e -> sb.append('|').append(e.toData()));
        return sb.toString();
    }

    // "event"-based methods
    public void onTrackUpdate(AudioTrack track)
    {
        // update bot status if applicable
        if(bot.getConfig().getSongInStatus())
        {
            if(track!=null && bot.getJDA().getGuilds().stream().filter(g -> g.getSelfMember().getVoiceState().inAudioChannel()).count()<=1)
                bot.getJDA().getPresence().setActivity(Activity.listening(track.getInfo().title));
            else
                bot.resetGame();
        }
    }
    
    public void onMessageDelete(Guild guild, long messageId)
    {
        Pair<Long,Long> pair = lastNP.get(guild.getIdLong());
        if(pair==null)
            return;
        if(pair.getValue() == messageId)
            lastNP.remove(guild.getIdLong());
    }
}
