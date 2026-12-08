/*
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license
 * agreements. See the NOTICE file distributed with this work for additional information regarding
 * copyright ownership. The ASF licenses this file to You under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package org.entermediadb.websocket.chat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.ai.AgentContext;
import org.entermediadb.asset.Asset;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.modules.BaseMediaModule;
import org.entermediadb.websocket.push.WebPushManager;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.WebPageRequest;
import org.openedit.data.QueryBuilder;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;
import org.openedit.hittracker.ListHitTracker;
import org.openedit.profile.UserProfile;
import org.openedit.users.User;
import org.openedit.util.DateStorageUtil;

public class ChatModule extends BaseMediaModule
{
	private static final Log log = LogFactory.getLog(ChatModule.class);

	public void loadMessage(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		String messageid = inReq.getRequestParameter("messageid");
		List messageids = new ArrayList(1);
		messageids.add(messageid);
		inReq.putPageValue("messageids", messageids);
		loadReactions(inReq);
		loadAttachments(inReq);

		Data chat = archive.getCachedData("chatterbox", messageid);
		inReq.putPageValue("chat", chat);
	}

	public void loadRecentChats(WebPageRequest inReq)
	{

		MediaArchive archive = getMediaArchive(inReq);

		Data channel = loadCurrentChannel(inReq);
		if (channel == null)
		{
			return;
		}

		String sortby = inReq.findActionValue("sortorder");
		if (sortby == null)
		{
			sortby = "dateDown";
		}

		QueryBuilder builder = archive.query("chatterbox");

		builder.named("messagesthitracker").exact("channel", channel.getId()).sort(sortby);

		UserProfile prof = inReq.getUserProfile();
		if (prof != null)
		{
			Collection blocked = prof.getValues("blockedusers");
			if (blocked != null && !blocked.isEmpty())
			{
				builder.notgroup("user", blocked);
			}
		}

		HitTracker results = builder.search(inReq);
		if (results != null)
		{
			results.setHitsPerPage(20);
			inReq.putPageValue(results.getHitsName(), results);
		}
	}

	/*
	 * 
	 * String entityid = inReq.getRequestParameter("entityid"); if(entityid == null) { entityid =
	 * inReq.findValue("entityid"); }
	 * 
	 * String moduleid = inReq.findValue("module"); if(moduleid == null) { moduleid =
	 * inReq.getRequestParameter("entitymoduleid"); } if(moduleid == null) { moduleid =
	 * "librarycollection"; } if (currenttopic == null) { currenttopic =
	 * topicsearcher.query().match("entityid",entityid).match("moduleid",
	 * moduleid).sort("name").searchOne(); } if (currenttopic == null) { currenttopic =
	 * topicsearcher.createNewData(); currenttopic.setValue("moduleid", moduleid);
	 * currenttopic.setValue("entityid", entityid); currenttopic.setName("General");
	 * topicsearcher.saveData(currenttopic); }
	 */

	public Data loadCurrentChannel(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);

		String channel = inReq.findValue("channel");
		Data currentchannel = (Data) inReq.getPageValue("currentchannel");
		if (currentchannel != null)
		{
			return currentchannel;
		}

		if (channel != null)
		{
			currentchannel = archive.getCachedData("channel", channel);
		}

		inReq.putPageValue("currentchannel", channel);
		return currentchannel;
	}

	public void loadPageOfChat(WebPageRequest inReq)
	{

		String name = inReq.findValue("hitsname");
		Searcher searcher = loadSearcher(inReq);
		HitTracker results = searcher.loadPageOfSearch(inReq);
		if (results == null)
		{
			results = (HitTracker) inReq.getPageValue(name);

		}
		if (results == null)
		{
			return;
		}
		inReq.putPageValue(name, results);

		Searcher chats = results.getSearcher();
		Collection page = results.getPageOfHits();
		if (page == null || page.isEmpty())
		{
			return;
		}

		ArrayList loaded = new ArrayList();
		String lastdateloaded = null;
		List messageids = new ArrayList(results.size());
		for (Iterator iterator = page.iterator(); iterator.hasNext();)
		{
			Data data = (Data) iterator.next();
			Data message = chats.loadData(data);
			if ("system".equals(message.get("messagetype")))
			{
				continue;
			}
			loaded.add(message);

			lastdateloaded = message.get("date");
			messageids.add(message.getId());
		}
		inReq.putPageValue("messageids", messageids);

		loadReactions(inReq);
		loadAttachments(inReq);

		// log.info("Chat loaded messages: " + loaded.size());
		Collections.reverse(loaded);
		ListHitTracker newtracker = new ListHitTracker(loaded);
		newtracker.setHitsPerPage(results.getHitsPerPage());

		inReq.putPageValue("messages", newtracker);

		inReq.putPageValue("lastloaded", lastdateloaded);

		String userid = null;
		if (inReq.getUser() != null)
		{
			userid = inReq.getUser().getId();
		}
		if (userid != null)
		{
			ChatManager manager = getChatManager(inReq);
			String channel = results.getSearchQuery().getInput("channel");
			manager.updateChatTopicLastChecked(channel, userid);
		}

		inReq.getSession().setAttribute("chatuser", inReq.getUser());
	}

	public void toggleReaction(WebPageRequest inReq)
	{
		String messageid = inReq.getRequestParameter("messageid");
		String character = inReq.getRequestParameter("reactioncharacter");
		MediaArchive archive = getMediaArchive(inReq);

		Data found = archive.query("chatterboxreaction").exact("messageid", messageid).exact("user", inReq.getUserName()).searchOne();
		if (found != null && found.getName().equals(character))
		{
			// if its the same then delete it
			archive.getSearcher("chatterboxreaction").delete(found, inReq.getUser());
			return;
		}
		if (found == null)
		{
			// Make sure message is valid?

			found = archive.getSearcher("chatterboxreaction").createNewData();
			found.setValue("messageid", messageid);
			found.setValue("user", inReq.getUserName());
		}
		found.setValue("date", new Date());
		found.setValue("name", character);
		archive.saveData("chatterboxreaction", found);

		List messageids = new ArrayList(1);
		messageids.add(messageid);
		inReq.putPageValue("messageids", messageids);
		loadReactions(inReq);
		// loadAttachments(inReq);
	}

	public void loadReactions(WebPageRequest inReq)
	{
		Collection messageids = (Collection) inReq.getPageValue("messageids");
		if (messageids == null || messageids.isEmpty())
		{
			return;
		}

		Collection reactionhits = getMediaArchive(inReq).query("chatterboxreaction").orgroup("messageid", messageids).sort("date").search();
		Map reactionspermessage = new HashMap();
		for (Iterator iterator = reactionhits.iterator(); iterator.hasNext();)
		{
			Data reaction = (Data) iterator.next();
			List reactions = (List) reactionspermessage.get(reaction.get("messageid"));
			if (reactions == null)
			{
				reactions = new ArrayList();
			}
			reactions.add(reaction);
			reactionspermessage.put(reaction.get("messageid"), reactions);
		}

		inReq.putPageValue("reactionspermessage", reactionspermessage);
	}

	public void loadAttachments(WebPageRequest inReq)
	{
		Collection messageids = (Collection) inReq.getPageValue("messageids");
		if (messageids == null || messageids.isEmpty())
		{
			// look into the request?
			String[] requestmessageids = inReq.getRequestParameters("messageids");
			if (requestmessageids != null)
			{
				messageids = Arrays.asList(requestmessageids);
				if (messageids == null || messageids.isEmpty())
				{
					return;
				}
			}
		}
		Collection reactionhits = getMediaArchive(inReq).query("chatterboxattachment").orgroup("messageid", messageids).sort("date").search();
		Map reactionspermessage = new HashMap();
		for (Iterator iterator = reactionhits.iterator(); iterator.hasNext();)
		{
			Data reaction = (Data) iterator.next();
			List reactions = (List) reactionspermessage.get(reaction.get("messageid"));
			if (reactions == null)
			{
				reactions = new ArrayList();
			}
			reactions.add(reaction);
			reactionspermessage.put(reaction.get("messageid"), reactions);
		}

		inReq.putPageValue("attachmentspermessage", reactionspermessage);
	}

	public void loadMoreMessages(WebPageRequest inReq)
	{

		MediaArchive archive = getMediaArchive(inReq);
		String channel = inReq.findValue("channel");
		String lastloaded = inReq.findValue("lastloaded");
		Date startdate = DateStorageUtil.getStorageUtil().parseFromStorage(lastloaded);
		Searcher chats = archive.getSearcher("chatterbox");

		// HitTracker recent = chats.query().match("channel",
		// channel).sort("dateUp").search();

		// inReq.putPageValue("messages", recent);

		HitTracker oldresults = chats.query().before("date", startdate).exact("channel", channel).sort("dateDown").search();
		oldresults.setHitsPerPage(10);
		// log.info(oldresults.getFriendlyQuery());
		String query = oldresults.getFriendlyQuery();
		Collection page = oldresults.getPageOfHits();
		ArrayList oldloaded = new ArrayList();
		String lastdateloaded = null;
		for (Iterator iterator = page.iterator(); iterator.hasNext();)
		{
			Data data = (Data) iterator.next();
			Data message = chats.loadData(data);
			oldloaded.add(message);
			lastdateloaded = message.get("date");
		}
		Collections.reverse(oldloaded);
		inReq.putPageValue("oldmessages", oldloaded);
		// inReq.putPageValue("lastloaded", lastdateloaded);
	}

	public void loadChatServer(WebPageRequest inReq)
	{

		ChatServer server = (ChatServer) getModuleManager().getBean("system", "chatServer");
		inReq.putPageValue("chatserver", server);
	}

	public void loadLastPageOfChats(WebPageRequest inReq)
	{

		MediaArchive archive = getMediaArchive(inReq);

		String channel = inReq.findValue("channel");

		Searcher chats = archive.getSearcher("chatterbox");

		HitTracker recent = chats.query().match("channel", channel).sort("dateUp").search(inReq);
		recent.setPage(recent.getTotalPages());
		inReq.putPageValue("messages", recent);

	}

	public ChatManager getChatManager(WebPageRequest inReq)
	{
		// For a collection show all the channel mod times
		String catalogid = inReq.findPathValue("catalogid");
		ChatManager manager = (ChatManager) getModuleManager().getBean(catalogid, "chatManager");
		inReq.putPageValue("chatManager", manager);
		return manager;

	}

	public void attachFiles(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		String topicid = inReq.getRequestParameter("channel");
		String collectionid = inReq.getRequestParameter("collectionid");
		String messageid = inReq.getRequestParameter("messageid");
		Collection savedassets = (Collection) inReq.getPageValue("savedassets");
		if (savedassets == null)
		{
			String attachedassetid = inReq.getRequestParameter("attachedassetid");
			if (attachedassetid != null)
			{
				Data attachedasset = archive.getCachedData("chatterboxattachment", attachedassetid);
				if (attachedasset != null)
				{
					archive.getSearcher("chatterboxattachment").delete(attachedasset, inReq.getUser());
				}

			}
			return;
		}

		Data chat = null;
		if (messageid != null)
		{
			chat = archive.getCachedData("chatterbox", messageid);
		}
		if (chat == null)
		{
			chat = archive.getSearcher("chatterbox").createNewData();
			if (collectionid != null)
			{
				chat.setValue("collectionid", collectionid);
			}
			String entityid = inReq.getRequestParameter("entityid");
			if (entityid != null)
			{
				chat.setValue("entityid", entityid);
				String moduleid = inReq.getRequestParameter("moduleid");
				chat.setValue("moduleid", moduleid);
			}
			chat.setValue("channel", topicid);
			chat.setValue("user", inReq.getUser());
			chat.setValue("date", new Date());
			archive.saveData("chatterbox", chat);
		}

		// Now the other table
		for (Iterator iterator = savedassets.iterator(); iterator.hasNext();)
		{
			Asset asset = (Asset) iterator.next();
			Data chatattchment = archive.getSearcher("chatterboxattachment").createNewData();
			chatattchment.setValue("date", new Date());
			chatattchment.setValue("messageid", chat.getId());
			chatattchment.setValue("user", inReq.getUserName());
			chatattchment.setValue("assetid", asset.getId());

			archive.getSearcher("chatterboxattachment").saveData(chatattchment, inReq.getUser());
		}

	}

	public void editMessage(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		String chatid = inReq.getRequestParameter("chatid");
		String message = inReq.getRequestParameter("chatter-msg");

		Data chat = null;
		if (chatid != null)
		{
			chat = archive.getData("chatterbox", chatid);
			if (message != null)
			{
				chat.setValue("message", message);
				archive.saveData("chatterbox", chat);
			}
		}
		else
		{
			chat = archive.getSearcher("chatterbox").createNewData();
			if (message != null)
			{
				chat.setValue("message", message);
			}
			chat.setValue("user", inReq.getUserName());
			chat.setValue("date", new Date());
			String channel = inReq.getRequestParameter("channel");
			String collectionid = inReq.getRequestParameter("collectionid");
			if (collectionid != null)
			{
				chat.setValue("collectionid", collectionid);
			}
			String entityid = inReq.getRequestParameter("entityid");
			if (entityid != null)
			{
				chat.setValue("entityid", entityid);
				String moduleid = inReq.getRequestParameter("moduleid");
				chat.setValue("moduleid", moduleid);
			}

			chat.setValue("channel", channel);

			archive.saveData("chatterbox", chat);
		}
		String channel = chat.get("channel");
		inReq.setRequestParameter("channel", channel);
		inReq.putPageValue("chat", chat);
		inReq.putPageValue("data", chat);

		archive.fireGeneralEvent(inReq.getUser(), "chatterbox", "messageedited", inReq.getPageMap());
	}

	public void clearChannel(WebPageRequest inReq)
	{

		MediaArchive archive = getMediaArchive(inReq);
		String channel = inReq.findValue("channel");

		Searcher chats = archive.getSearcher("chatterbox");

		HitTracker recent = chats.query().match("channel", channel).sort("dateUp").search(inReq);

		for (Iterator iterator = recent.iterator(); iterator.hasNext();)
		{
			Data hit = (Data) iterator.next();
			chats.delete(hit, null);
		}
	}

	/** Channel type of the public (no login) sales bot chat. */
	public static final String PUBLIC_CHANNEL_TYPE = "emesalesbotchat";

	/** The user a public visitor chats as. Every visitor shares it; the channel id is what separates them. */
	public static final String ANONYMOUS_USER = "anonymous";

	/**
	 * History of a public sales bot channel. Only channels of {@link #PUBLIC_CHANNEL_TYPE} are served, so this
	 * cannot be used to read anyone's private chat.
	 */
	public void loadPublicChannelHistory(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		String channelid = inReq.getRequestParameter("channel");
		if (channelid == null)
		{
			return;
		}
		Data channel = archive.getCachedData("channel", channelid);
		if (channel == null || !PUBLIC_CHANNEL_TYPE.equals(channel.get("channeltype")))
		{
			return;
		}
		inReq.putPageValue("messages", archive.query("chatterbox").exact("channel", channelid).not("messagetype", "system").sort("dateDown").search(inReq));
	}

	/**
	 * Load existing channel or creates new
	 * 
	 * @param inReq
	 */
	public void loadChatChannel(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		Searcher channelsearcher = archive.getSearcher("channel");
		String channel = inReq.findValue("channel");
		MultiValued currentchannel = null;

		if (channel == null)
		{
			channel = inReq.getRequestParameter("channel");

			currentchannel = (MultiValued) inReq.getPageValue("currentchannel");
			if (currentchannel != null)
			{
				return;
			}
		}

		if (channel != null)
		{
			currentchannel = (MultiValued) archive.getCachedData("channel", channel);
			if (currentchannel != null && PUBLIC_CHANNEL_TYPE.equals(inReq.findValue("channeltype")) && !PUBLIC_CHANNEL_TYPE.equals(currentchannel.get("channeltype")))
			{
				// The public endpoint must never attach to someone's private channel
				currentchannel = null;
			}
			if (currentchannel != null)
			{
				inReq.putPageValue("currentchannel", currentchannel);
				return;
			}
		}
		String channeltype = inReq.findValue("channeltype");
		if (channeltype == null)
		{
			throw new IllegalArgumentException("channeltype is required");
		}

		String channeldatamodule = inReq.findValue("channeldatamodule");
		if (channeldatamodule == null)
		{
			channeldatamodule = inReq.findValue("module");
		}

		String entityid = null;
		if (PUBLIC_CHANNEL_TYPE.equals(channeltype))
		{
			// The public bot answers as the profile fixed in its xconf; a visitor cannot pick another one
			entityid = inReq.findActionValue("entityid");
			if (entityid == null)
			{
				entityid = inReq.findValue("entityid");
			}
		}
		else
		{
			entityid = inReq.getRequestParameter("dataid");
			if (entityid == null)
			{
				entityid = inReq.getRequestParameter("entityid");
			}
			if (entityid == null)
			{
				entityid = inReq.findValue("entityid");
			}
		}

		if ("librarycollection".equals(channeldatamodule))
		{
			Data librarycol = (Data) inReq.getPageValue("librarycol");
			if (librarycol != null)
			{
				entityid = librarycol.getId();
			}
		}

		if ("emeprofile".equals(channeldatamodule))
		{
			Data emeprofile = (Data) inReq.getPageValue("myemeprofile");
			if (emeprofile != null && !PUBLIC_CHANNEL_TYPE.equals(channeltype))
			{
				entityid = emeprofile.getId();
			}
		}

		Data entity = (Data) inReq.getPageValue("entity");
		if (entityid == null && entity != null)
		{
			entityid = entity.getId();
		}

		if (entity == null && entityid != null && channeldatamodule != null)
		{
			entity = archive.getCachedData(channeldatamodule, entityid);
		}

		// The public sales bot has no user to find an old channel by: every visit gets its own channel
		boolean createnew = Boolean.parseBoolean(inReq.getRequestParameter("createnew")) || PUBLIC_CHANNEL_TYPE.equals(channeltype);

		// Search channel
		if (currentchannel == null && !createnew)
		{
			currentchannel = findExistingChannel(inReq, channelsearcher, entity, channeldatamodule, channeltype);
		}

		if (currentchannel != null)
		{
			Calendar now = Calendar.getInstance();
			now.add(Calendar.SECOND, -1);
			currentchannel.setValue("refreshdate", now.getTime());
			channelsearcher.saveData(currentchannel);

			inReq.putPageValue("currentchannel", currentchannel);

			if (!"finished".equals(currentchannel.get("channelstatus")))
			{
				return;
			}
		}

		// Create New Channel
		User user = inReq.getUser();
		String channeluser = null;
		if (user != null)
		{
			channeluser = user.getUserName();
		}
		else if (PUBLIC_CHANNEL_TYPE.equals(channeltype))
		{
			channeluser = ANONYMOUS_USER;
		}
		else
		{
			throw new IllegalArgumentException("User is required");
		}
		currentchannel = (MultiValued) channelsearcher.createNewData();
		String channelname = null;
		if ("emeprofile".equals(channeldatamodule))
		{
			channelname = user != null ? user.getScreenName() : (entity != null ? entity.getName() : null);
		}
		else if (entity != null)
		{
			channelname = entity.getName();
		}

		currentchannel.setName(channelname);
		// Could be null if we are in general chat
		currentchannel.setValue("searchtype", channeldatamodule);
		currentchannel.setValue("dataid", entityid);

		currentchannel.setValue("user", channeluser);
		currentchannel.setValue("channeltype", channeltype);

		Calendar now = Calendar.getInstance();
		now.add(Calendar.SECOND, -1);
		currentchannel.setValue("refreshdate", now.getTime());

		channelsearcher.saveData(currentchannel);

		inReq.setRequestParameter("channel", currentchannel.getId());
		inReq.putPageValue("currentchannel", currentchannel);
		inReq.putPageValue("createnew", false);
	}

	/**
	 * Gets the chat history of a channel
	 * 
	 * @param inReq
	 */
	public void loadChannelHistory(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		String channelid = inReq.getRequestParameter("channelid");
		if (channelid == null)
		{
			return;
		}
		AgentContext agentContext = (AgentContext) archive.getCacheManager().get("agentContext", channelid);

		Searcher searcher = archive.getSearcher("agentcontext");

		if (agentContext == null)
		{
			agentContext = (AgentContext) searcher.query().exact("channel", channelid).searchOne();
			if (agentContext == null)
			{
				agentContext = (AgentContext) getMediaArchive(inReq).getBean("baseAgentContext", false);
			}

			Data channel = archive.getCachedData("channel", channelid);
			if (channel == null)
			{
				return;
			}

			agentContext.setValue("channel", channel.getId());
			String entitymoduleid = channel.get("searchtype");
			if (channel.get("dataid") != null)
			{
				agentContext.setValue("entityid", channel.get("dataid"));
				agentContext.setValue("entitymoduleid", entitymoduleid);
			}
			agentContext.setChannel(channel);

			searcher.saveData(agentContext);

		}

		String sortby = inReq.findActionValue("sortorder");
		if (sortby == null)
		{
			sortby = "dateDown";
		}

		QueryBuilder builder = archive.query("chatterbox");

		builder.named("messagesthitracker").exact("channel", agentContext.getChannel().getId()).not("messagetype", "system").sort(sortby);

		UserProfile prof = inReq.getUserProfile();
		if (prof != null)
		{
			Collection blocked = prof.getValues("blockedusers");
			if (blocked != null && !blocked.isEmpty())
			{
				builder.notgroup("user", blocked);
			}
		}

		HitTracker results = builder.search(inReq);
		if (results != null)
		{
			results.setHitsPerPage(20);
			inReq.putPageValue("messages", results);
		}
	}

	protected MultiValued findExistingChannel(WebPageRequest inReq, Searcher channelsearcher, Data entity, String channeldatamodule, String channeltype)
	{
		MultiValued currentchannel = null;
		if ("agenttutorchat".equals(channeltype))
		{
			currentchannel = (MultiValued) channelsearcher.query().exact("dataid", entity).exact("searchtype", channeldatamodule).exact("user", inReq.getUserName()).sort("refreshdateDown").searchOne();
			return currentchannel;
		}

		if ("emechatbotvendorchat".equals(channeltype))
		{
			// A chatbot visitor keeps one channel per vendor, only their own
			currentchannel = (MultiValued) channelsearcher.query().exact("dataid", entity).exact("searchtype", channeldatamodule).exact("user", inReq.getUserName()).sort("refreshdateDown").searchOne();
			return currentchannel;
		}

		if ("emeteamchat".equals(channeltype) && "librarycollection".equals(channeldatamodule) && entity != null)
		{
			// A project's team chat is one persistent channel (web and app share it), not hourly sessions
			// Todo: add 1 week expiration to create a new channel for the same project
			currentchannel = (MultiValued) channelsearcher.query().exact("dataid", entity).exact("searchtype", channeldatamodule).sort("refreshdateDown").searchOne();
			return currentchannel;
		}

		Calendar now = DateStorageUtil.getStorageUtil().createCalendar();
		now.add(Calendar.HOUR_OF_DAY, -1);

		// TODO: Add flag for multi user
		if (entity != null)
		{
			boolean isowner = false;
			if (channeltype.equals("agententitychat"))
			{
				isowner = inReq.getUserName().equals(entity.get("owner"));
				if (isowner)
				{
					// Owner of the entity can see all chats
					currentchannel =
						(MultiValued) channelsearcher.query().exact("dataid", entity.getId()).exact("searchtype", channeldatamodule).after("refreshdate", now.getTime()).sort("refreshdateDown").searchOne();
				}
				else
				{
					currentchannel = (MultiValued) channelsearcher.query()
						.exact("dataid", entity.getId())
						.exact("searchtype", channeldatamodule)
						.exact("user", inReq.getUserName())
						.after("refreshdate", now.getTime())
						.sort("refreshdateDown")
						.searchOne();
				}
			}
			else
			{
				currentchannel =
					(MultiValued) channelsearcher.query().exact("dataid", entity.getId()).exact("searchtype", channeldatamodule).after("refreshdate", now.getTime()).sort("refreshdateDown").searchOne();
			}
		}
		else
		{
			// By user
			currentchannel = (MultiValued) channelsearcher.query().exact("user", inReq.getUserName()).missing("dataid").after("refreshdate", now.getTime()).sort("refreshdateDown").searchOne();
		}

		return currentchannel;
	}

	public void loadUserChannels(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		Searcher channelsearcher = archive.getSearcher("channel");
		Collection channels = channelsearcher.query().exact("user", inReq.getUserName()).sort("refreshdateDown").search();
		inReq.putPageValue("userchannels", channels);
	}

	public void createMessage(WebPageRequest inReq)
	{
		String channel = inReq.getRequestParameter("channel");
		Data chat = getMediaArchive(inReq).getSearcher("chatterbox").createNewData();
		chat.setValue("channel", channel);
		chat.setValue("user", inReq.getUserName());
		chat.setValue("date", new Date());
		chat.setValue("chatmessagestatus", "completed");
		getMediaArchive(inReq).saveData("chatterbox", chat);
		inReq.putPageValue("chat", chat);
		inReq.putPageValue("data", chat);

	}

	/**
	 * Returns the server's current VAPID public key so the browser always subscribes with the key
	 * matching the private key WebPushManager actually signs with, instead of relying on a copy
	 * hardcoded in JS that can drift if the server key is ever regenerated.
	 */
	public void loadPushPublicKey(WebPageRequest inReq) throws Exception
	{
		WebPushManager manager = (WebPushManager) getModuleManager().getBean("system", "webPushManager");
		inReq.putPageValue("pushpublickey", manager.getVapidPublicKeyBase64Url());
	}

	/**
	 * Saves (or updates) the calling user's browser push subscription in the "userendpoint" table. One
	 * record per user, keyed by user id, so a re-subscription overwrites the old endpoint instead of
	 * creating a duplicate. The user id comes from the session, never from the request parameters.
	 */
	public void savePushSubscription(WebPageRequest inReq)
	{
		String userid = inReq.getUserName();
		if (userid == null || userid.trim().isEmpty())
		{
			log.warn("savePushSubscription called without a logged in user");
			inReq.putPageValue("error", "not logged in");
			return;
		}
		String endpoint = inReq.getRequestParameter("endpoint");
		String p256dh = inReq.getRequestParameter("p256dh");
		if (endpoint == null || endpoint.trim().isEmpty() || p256dh == null || p256dh.trim().isEmpty())
		{
			inReq.putPageValue("error", "missing endpoint or p256dh");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		Data endpointdata = (Data) archive.getSearcher("usernotificationendpoint").createNewData();
		endpointdata.setId(userid);
		endpointdata.setValue("user", userid);
		endpointdata.setValue("endpoint", endpoint);
		endpointdata.setValue("p256dh", p256dh);
		String auth = inReq.getRequestParameter("auth");
		if (auth != null && !auth.trim().isEmpty())
		{
			endpointdata.setValue("auth", auth);
		}
		endpointdata.setValue("dateupdated", new Date());
		archive.saveData("usernotificationendpoint", endpointdata);
		log.info("Saved push subscription for user " + userid);
		inReq.putPageValue("data", endpointdata);
	}

	/**
	 * Removes the calling user's browser push subscription from the "userendpoint" table, e.g. when the
	 * user unsubscribes in the browser.
	 */
	public void deletePushSubscription(WebPageRequest inReq)
	{
		String userid = inReq.getUserName();
		if (userid == null || userid.trim().isEmpty())
		{
			inReq.putPageValue("error", "not logged in");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		Data endpointdata = archive.getData("userendpoint", userid);
		if (endpointdata != null)
		{
			archive.getSearcher("userendpoint").delete(endpointdata, inReq.getUser());
			log.info("Deleted push subscription for user " + userid);
		}
		inReq.putPageValue("deleted", endpointdata != null);
	}

}
