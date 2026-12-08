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

import java.awt.AWTException;
import java.awt.Image;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.TrayIcon.MessageType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.asset.Asset;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.google.GoogleManager;
import org.entermediadb.projects.ProjectManager;
import org.entermediadb.websocket.push.WebPushManager;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.ModuleManager;
import org.openedit.MultiValued;
import org.openedit.cache.CacheManager;
import org.openedit.data.Searcher;
import org.openedit.data.SearcherManager;
import org.openedit.data.ValuesMap;
import org.openedit.profile.UserProfile;
import org.openedit.users.Permissions;
import org.openedit.users.User;
import org.openedit.util.DateStorageUtil;
import org.openedit.util.ExecutorManager;
import org.openedit.util.JSONParser;

public class ChatServer
{

	private static final Log log = LogFactory.getLog(ChatServer.class);

	private Set<ChatConnection> connections = new CopyOnWriteArraySet<ChatConnection>();

	private static final String CACHENAME = "ChatServer";

	protected CacheManager fieldCacheManager;
	protected ModuleManager fieldModuleManager;
	protected SearcherManager fieldSearcherManager;
	protected JSONParser fieldJSONParser;
	protected Collection<ChatBroadcastListener> fieldChatBroadcastListeners = new HashSet<>();

	public void addChatBroadcastListener(ChatBroadcastListener inListener)
	{
		fieldChatBroadcastListeners.add(inListener);
	}

	public JSONParser getJSONParser()
	{
		if (fieldJSONParser == null)
		{
			fieldJSONParser = new JSONParser();
		}
		return fieldJSONParser;
	}

	public SearcherManager getSearcherManager()
	{
		if (fieldSearcherManager == null)
		{
			fieldSearcherManager = (SearcherManager) getModuleManager().getBean("searcherManager");
		}
		return fieldSearcherManager;
	}

	public void setSearcherManager(SearcherManager inSearcherManager)
	{
		fieldSearcherManager = inSearcherManager;
	}

	public ModuleManager getModuleManager()
	{
		return fieldModuleManager;
	}

	public void setModuleManager(ModuleManager inModuleManager)
	{
		fieldModuleManager = inModuleManager;
	}

	public CacheManager getCacheManager()
	{
		if (fieldCacheManager == null)
		{
			fieldCacheManager = (CacheManager) getModuleManager().getBean("cacheManager");// new CacheManager();
		}

		return fieldCacheManager;
	}

	public void setCacheManager(CacheManager inCacheManager)
	{
		fieldCacheManager = inCacheManager;
	}

	public void removeConnection(ChatConnection inChatConnection)
	{
		for (Iterator iterator = connections.iterator(); iterator.hasNext();)
		{
			ChatConnection annotationConnection2 = (ChatConnection) iterator.next();

			if (inChatConnection == annotationConnection2)
			{
				connections.remove(annotationConnection2);
				break;
			}
		}
	}

	public void addConnection(ChatConnection inConnection)
	{
		String sessionid = inConnection.getSessionId();
		ArrayList toremove = new ArrayList();
		for (Iterator iterator = connections.iterator(); iterator.hasNext();)
		{
			ChatConnection chatConnection = (ChatConnection) iterator.next();
			String oldid = chatConnection.getSessionId();
			if (oldid.equals(sessionid))
			{
				toremove.add(chatConnection);
			}
		}

		connections.removeAll(toremove);

		// TODO Auto-generated method stub
		connections.add(inConnection);
	}

	public void broadcastRemovedMessage(String inCatalogId, Data inData)
	{
		JSONObject inMap = new JSONObject(inData.getProperties());
		// Command
		Date date = (Date) inData.getValue("date");
		if (date != null)
		{
			date = new Date();
		}

		inMap.put("date", DateStorageUtil.getStorageUtil().getJsonFormat().format(date));
		inMap.put("messageid", inData.getId());
		inMap.put("command", "messageremoved");
		String message = (String) inData.get("messageplain");
		if (message == null)
		{
			message = (String) inData.get("message");
		}
		inMap.put("message", message);
		broadcastMessage(inCatalogId, inMap);
	}

	public void broadcastMessage(String inCatalogId, Data inData)
	{
		JSONObject inMap = new JSONObject(inData.getProperties().toMap());
		// Command
		Date date = (Date) inData.getValue("date");
		if (date != null)
		{
			date = new Date();
		}

		inMap.put("date", DateStorageUtil.getStorageUtil().getJsonFormat().format(date));
		inMap.put("messageid", inData.getId());
		inMap.put("command", "messagereceived");

		// Clients render "message" (Quill Delta JSON or HTML); "messageplain" is for previews and notifications
		String messageplain = inData.get("messageplain");
		inMap.put("messageplain", messageplain);

		String message = inData.get("message");
		if (message == null)
		{
			message = messageplain;
		}
		inMap.put("message", message);
		inMap.put("messagetype", inData.get("messagetype"));
		inMap.put("agentcontextvalues", inData.get("agentcontextvalues"));
		broadcastMessage(inCatalogId, inMap);
	}

	public void broadcastMessage(JSONObject inMap)
	{
		String inCatalogId = (String) inMap.get("catalogid");
		broadcastMessage(inCatalogId, inMap);
	}

	public synchronized void broadcastMessage(String catalogid, JSONObject inMap)
	{
		MediaArchive archive = (MediaArchive) getModuleManager().getBean(catalogid, "mediaArchive");

		String channelid = (String) inMap.get("channel");

		if (catalogid != null && channelid != null)
		{
			final ChatManager manager = getChatManager(catalogid);

			// log.info("Sending " + inMap.toJSONString() +" to " + connections.size() + "
			// Clients");

			MultiValued channel = (MultiValued) archive.getCachedData("channel", channelid);
			String channelmoduleid = channel.get("searchtype");

			String usermessageid = null;
			if (inMap.get("user") != null)
			{
				usermessageid = inMap.get("user").toString();
			}
			String messageid = (String) inMap.get("messageid");
			if (channelid != null)
			{
				if (channelmoduleid != null && "librarycollection".equals(channelmoduleid))
				{
					manager.updateChatTopicLastModified(channel.get("dataid"), usermessageid, messageid);
				}

			}

			ProjectManager projectmanager = getProjectManager(catalogid);
			if (inMap.get("name") == null)
			{
				User user = archive.getUser(usermessageid);
				if (user != null)
				{
					inMap.put("name", user.getScreenName());
				}
			}

			Boolean broadcastAll = (Boolean) inMap.get("broadcastall");

			if (broadcastAll != null && broadcastAll)
			{
				for (Iterator iterator = connections.iterator(); iterator.hasNext();)
				{
					ChatConnection chatConnection = (ChatConnection) iterator.next();
					chatConnection.sendMessage(inMap);
				}
				return;
			}

			if (channel == null)
			{
				log.error("Channel not found trying to broadcast message: " + channelid + " Message: " + inMap.toJSONString()); // should not happen
				return;
			}
			Data module = null;
			Data entity = null;
			Set userids = new HashSet();

			if (channelmoduleid == null)
			{
				// Legacy fix for OI
				if (inMap.get("moduleid") != null)
				{
					channelmoduleid = (String) inMap.get("moduleid");
					if (channelmoduleid != null)
					{
						channel.setValue("searchtype", channelmoduleid);
						archive.getSearcher("channel").saveData(channel);
					}
				}
				// else {
				// throw new OpenEditException("No dataid defined");
				// }
			}

			if (channelmoduleid != null)
			{
				// module = archive.getCachedData("module", moduleid);

				String entityid = (String) inMap.get("dataid");
				if (entityid == null || entityid.equals("") || entityid.equals("null"))
				{
					entityid = channel.get("dataid");
				}
				if (entityid == null && channel != null)
				{
					entityid = (String) inMap.get("collectionid"); // For OI chats attached to a collectionid
				}
				if (entityid != null)
				{
					entity = archive.getCachedData(channelmoduleid, entityid);
				}

				if (channelmoduleid.equals("librarycollection") && entity != null)
				{
					userids = projectmanager.listTeam(entity);
				}
				else
				{
					// Todo: other Entities

					/*
					 * Collection<AddedPermission> permissions =
					 * archive.getPermissionManager().loadEntityPermissions(module, entity);
					 * 
					 * 
					 * for (Iterator iterator = permissions.iterator(); iterator.hasNext();) { AddedPermission
					 * addedPermission = (AddedPermission) iterator.next(); if
					 * (addedPermission.getPermissionType().equals("users")) {
					 * userids.add(addedPermission.getData().getId()); }
					 * 
					 * }
					 */
				}
				String channeltype = channel.get("channeltype");
				if (channeltype != null && channeltype.startsWith("agent"))
				{
					userids.add("agent");
				}

				userids.add(usermessageid); // always the message author

				userids.add(channel.get("user"));
			}

			for (Iterator iterator = connections.iterator(); iterator.hasNext();)
			{
				ChatConnection chatConnection = (ChatConnection) iterator.next();
				String connectionUser = chatConnection.getUserId();
				// log.info("Sending message to: " + connectionUser);
				// The shared public "anonymous" user must not match by name, or every public visitor would
				// receive every other visitor's messages; they get theirs through the channel match below
				if (userids != null && userids.contains(connectionUser) && !ChatModule.ANONYMOUS_USER.equals(connectionUser))
				{
					// User is onTeam and connected, send message
					chatConnection.sendMessage(inMap);
				}
				else
				{
					String connectionChanelId = chatConnection.getChannelId();

					UserProfile userprofile = archive.getUserProfile(chatConnection.getUserId());
					Permissions userpermissions = userprofile.getPermissions();

					//if (channelid.equals(connectionChanelId) && userpermissions.canEntity(module, entity, "view"))
					if (channelid.equals(connectionChanelId) )
					{
						// If connected user is navigating the channel and has permission to view
						chatConnection.sendMessage(inMap);
					}
				}
			}

			// For people who are logged in, mark that they checked already
			getExecutorManager(catalogid).execute(new Runnable() {
				@Override
				public void run()
				{
					String channelid = (String) inMap.get("channel");

					for (ChatBroadcastListener listener : fieldChatBroadcastListeners)
					{
						// listener.onBroadcast(channel, inData);
					}

					for (Iterator iterator = connections.iterator(); iterator.hasNext();)
					{
						ChatConnection chatConnection = (ChatConnection) iterator.next();
						String connectedUser = chatConnection.getUserId();
						if (connectedUser != null)
						{
							manager.updateChatTopicLastChecked(String.valueOf(channelid), connectedUser);
						}
					}
				}
			});

			// Push browser notifications to subscribed users who are not currently connected
			final Set pushUserids = userids;
			final String pushAuthorId = usermessageid;
			pushUserids.remove(usermessageid); // remove the message author from push notifications
			pushUserids.remove("agent"); // remove the agent
			final Data pushEntity = entity;
			// A chat with an EME Server: the app opens that server's chat when the push is tapped
			final String pushServerId = channel != null && "emeserver".equals(channel.get("searchtype")) ? channel.get("dataid") : null;
			getExecutorManager(catalogid).execute(new Runnable() {
				@Override
				public void run()
				{
					WebPushManager webPushManager = getWebPushManager();
					if (webPushManager == null)
					{
						return;
					}

					Object command = inMap.get("command");
					if ("messageappend".equals(command) || "messagereplace".equals(command))
					{
						return; // A message being built up on screen is not a new message to push
					}
					Object messageText = inMap.get("message");
					if (!inMap.get("messagetype").equals("message"))
					{
						return; // Only push real messages
					}
					if (messageText == null)
					{
						messageText = inMap.get("messageplain");
					}
					if (messageText == null)
					{
						return; // No message to push
					}

					Set connectedUsers = new HashSet();
					for (Iterator iterator = connections.iterator(); iterator.hasNext();)
					{
						ChatConnection chatConnection = (ChatConnection) iterator.next();
						connectedUsers.add(chatConnection.getUserId());
					}

					JSONObject pushPayload = new JSONObject();
					Object authorName = inMap.get("name");
					pushPayload.put("name", authorName != null ? authorName.toString() : "New message");
					String topic = null;
					if (pushEntity != null)
					{
						Object entityName = pushEntity.get("name");
						if (entityName != null && !entityName.toString().equals(""))
						{
							topic = entityName.toString();
						}
					}
					if (topic == null)
					{
						topic = String.valueOf(inMap.get("channel"));
					}
					pushPayload.put("topic", topic);
					pushPayload.put("message", messageText.toString());

					if (inMap.get("icon") != null)
					{
						pushPayload.put("icon", inMap.get("icon").toString());
					}

					for (Iterator iterator = pushUserids.iterator(); iterator.hasNext();)
					{
						String pushUserId = (String) iterator.next();
						if (pushUserId == null || "agent".equals(pushUserId) || "anonymous".equals(pushUserId))
						{
							continue;
						}
						if (connectedUsers.contains(pushUserId))
						{
							// Already delivered over the live WebSocket connection
							// continue;
						}
						try
						{
							webPushManager.pushToUser(catalogid, pushUserId, pushPayload.toJSONString());
						}
						catch (Exception e)
						{
							log.error("Web push failed for user " + pushUserId, e);
						}
					}

					// Mobile app push: every device of a user subscribes to the user's FCM topic
					GoogleManager googleManager = (GoogleManager) getModuleManager().getBean(catalogid, "googleManager");
					Object channelId = inMap.get("channel");
					for (Iterator iterator = pushUserids.iterator(); iterator.hasNext();)
					{
						String pushUserId = (String) iterator.next();
						if (pushUserId == null || "agent".equals(pushUserId) || "anonymous".equals(pushUserId))
						{
							continue;
						}
						Map extra = new HashMap();
						extra.put("user", String.valueOf(pushAuthorId));
						extra.put("channel", String.valueOf(channelId));
						extra.put("type", "message");
						if (pushServerId != null)
						{
							extra.put("serverid", pushServerId);
						}
						try
						{
							googleManager.notifyTopic(GoogleManager.userTopic(pushUserId), null, pushPayload.get("name").toString(), messageText.toString(), extra);
						}
						catch (Exception e)
						{
							log.error("Firebase push failed for user " + pushUserId, e);
						}
					}
				}
			});
		}
	}

	public Data saveMessage(final JSONObject inMap)
	{
		String catalogid = (String) inMap.get("catalogid");
		MediaArchive archive = (MediaArchive) getModuleManager().getBean(catalogid, "mediaArchive");

		Searcher chatsearcher = archive.getSearcher("chatterbox");
		Data channel = loadChannel(archive, inMap);

		String userid = (String) inMap.get("user").toString();

		// long now = System.currentTimeMillis() - 9*1000;
		// Data lastOne =
		// chats.query().exact("channel",channel.getId()).after("date",new
		// Date(now)).sort("dateDown").searchOne();

		ValuesMap values = new ValuesMap(inMap);

		Data chat = chatsearcher.createNewData();
		chat.setValue("date", new Date());
		chat.setValue("user", userid);
		chat.setValue("channel", channel.getId());
		String dataid = values.getString("dataid");
		if (dataid == null)
		{
			dataid = values.getString("entityid");
		}
		chat.setValue("entityid", dataid);
		chat.setValue("moduleid", values.getString("moduleid"));
		chat.setValue("collectionid", values.getString("collectionid"));
		chat.setValue("chatmessagestatus", "received");

		String functionname = values.getString("functionname");
		chat.setValue("functionname", functionname);

		String nextfunctionname = values.getString("nextfunctionname");
		chat.setValue("nextfunctionname", nextfunctionname);

		String newmessage = values.getString("message");
		chat.setValue("message", newmessage);

		String messagetype = (String) inMap.get("messagetype");

		if (messagetype == null)
		{
			messagetype = "message";
		}

		chat.setValue("messagetype", messagetype);
		chat.setValue("replytoid", values.getString("replytoid"));

		String agentContext = (String) inMap.get("agentcontext");
		if (agentContext != null)
		{
			chat.setValue("agentcontextvalues", agentContext);
		}

		chatsearcher.saveData(chat);

		channel.setValue("refreshdate", new Date());
		archive.saveData("channel", channel);

		User user = archive.getUser(userid);

		archive.fireDataEvent(user, "chatterbox", "saved", chat);

		archive.fireSharedMediaEvent("llm/monitorchats"); // TODO: move to generic event

		String messageid = chat.getId();
		inMap.put("messageid", messageid);

		return chat;
	}

	public Data loadChannel(MediaArchive inArchive, Map inChannelInfo)
	{
		Searcher channelSearcher = inArchive.getSearcher("channel");
		String channelid = (String) inChannelInfo.get("channel");

		Data channel = inArchive.getCachedData("channel", channelid);

		if (channel == null)
		{
			channel = channelSearcher.createNewData();
			channel.setId(channelid);
			String channeltype = (String) inChannelInfo.get("channeltype");
			channel.setValue("channeltype", channeltype);
			log.info("Channel not found, creating channel: " + channelid);
		}

		String playbackentityid = (String) inChannelInfo.get("playbackentityid");
		String playbackentitymoduleid = (String) inChannelInfo.get("playbackentitymoduleid");
		if (playbackentitymoduleid != null && playbackentityid != null)
		{
			channel.setValue("playbackentityid", playbackentityid);
			channel.setValue("playbackentitymoduleid", playbackentitymoduleid);
		}

		Object pbsection = inChannelInfo.get("playbacksection");
		if (pbsection != null)
		{
			Integer playbacksection = Integer.parseInt(String.valueOf(pbsection));
			if (playbacksection != null)
			{
				channel.setValue("playbacksection", playbacksection);
				inChannelInfo.put("messagetype", "system");
			}
		}

		channelSearcher.saveData(channel);

		return channel;
	}

	/* Desktop notificationsss */

	public void displayTray(String message) throws AWTException
	{
		// Obtain only one instance of the SystemTray object
		SystemTray tray = SystemTray.getSystemTray();

		String chatmessage = message;
		// If the icon is a file
		Image image = Toolkit.getDefaultToolkit().createImage("\"https://entermediadb.org/entermediadb/mediadb/services/module/asset/downloads/preset/2019/12/f0/94a/image200x200.png\"");
		// Alternative (if the icon is on the classpath):
		// Image image =
		// Toolkit.getDefaultToolkit().createImage(getClass().getResource("icon.png"));

		TrayIcon trayIcon = new TrayIcon(image, "Tray Demo");
		// Let the system resize the image if needed
		trayIcon.setImageAutoSize(true);
		// Set tooltip text for the tray icon
		trayIcon.setToolTip("EntermediaNotifications");
		tray.add(trayIcon);

		trayIcon.displayMessage("EntermediaDB", chatmessage, MessageType.NONE);
	}

	public ExecutorManager getExecutorManager(String inCatalogId)
	{
		ExecutorManager queue = (ExecutorManager) getModuleManager().getBean(inCatalogId, "executorManager");
		return queue;
	}

	public ChatManager getChatManager(String inCatalogId)
	{
		ChatManager queue = (ChatManager) getModuleManager().getBean(inCatalogId, "chatManager");
		return queue;
	}

	public WebPushManager getWebPushManager()
	{
		WebPushManager manager = (WebPushManager) getModuleManager().getBean("system", "webPushManager");
		return manager;
	}

	public ProjectManager getProjectManager(String inCatalogId)
	{
		ProjectManager queue = (ProjectManager) getModuleManager().getBean(inCatalogId, "projectManager");
		return queue;
	}

	public void approveAsset(JSONObject inMap)
	{
		String catalogid = (String) inMap.get("catalogid");
		MediaArchive archive = (MediaArchive) getModuleManager().getBean(catalogid, "mediaArchive");
		Asset asset = archive.getAsset((String) inMap.get("assetid"));
		User user = archive.getUser((String) inMap.get("user"));
		String entityid = (String) inMap.get("entityid");
		if (entityid == null)
		{
			entityid = (String) inMap.get("collectionid");
		}
		String moduleid = String.valueOf(inMap.get("moduleid"));
		if (moduleid == null)
		{
			moduleid = "librarycollection";
		}
		String message = (String) inMap.get("message");

		archive.getProjectManager().approveAsset(asset, user, message, entityid, false);

		Searcher chats = archive.getSearcher("chatterbox");
		Data chat = chats.createNewData();
		chat.setValue("date", new Date());
		chat.setValue("message", message);
		chat.setValue("user", inMap.get("user"));
		chat.setValue("channel", inMap.get("channel"));
		chat.setValue("messagetype", "approved");
		chat.setValue("channeltype", "asset");
		chat.setValue("collectionid", entityid);
		chat.setValue("entityid", entityid);
		chat.setValue("moduleid", moduleid);
		chats.saveData(chat);
		inMap.put("messageid", chat.getId());

	}

	public void rejectAsset(JSONObject inMap)
	{
		String catalogid = (String) inMap.get("catalogid");
		MediaArchive archive = (MediaArchive) getModuleManager().getBean(catalogid, "mediaArchive");
		Asset asset = archive.getAsset((String) inMap.get("assetid"));
		User user = archive.getUser((String) inMap.get("user"));
		String entityid = (String) inMap.get("entityid");
		if (entityid == null)
		{
			entityid = (String) inMap.get("collectionid");
		}
		String moduleid = String.valueOf(inMap.get("moduleid"));
		if (moduleid == null)
		{
			moduleid = "librarycollection";
		}
		String message = (String) inMap.get("message");

		archive.getProjectManager().rejectAsset(asset, user, message, entityid, false);

		Searcher chats = archive.getSearcher("chatterbox");
		Data chat = chats.createNewData();
		chat.setValue("date", new Date());
		chat.setValue("message", message);
		chat.setValue("user", inMap.get("user"));
		chat.setValue("channel", inMap.get("channel"));
		chat.setValue("channeltype", "asset");
		chat.setValue("messagetype", "rejected");
		chat.setValue("collectionid", entityid);
		chat.setValue("entityid", entityid);
		chat.setValue("moduleid", moduleid);
		chats.saveData(chat);
		inMap.put("messageid", chat.getId());

	}

}
// private static class EchoMessageHandlerBinary
// implements MessageHandler.Partial<ByteBuffer> {
//
// private final RemoteEndpoint.Basic remoteEndpointBasic;
//
// private EchoMessageHandlerBinary(RemoteEndpoint.Basic remoteEndpointBasic) {
// this.remoteEndpointBasic = remoteEndpointBasic;
// }
//
// @Override
// public void onMessage(ByteBuffer message, boolean last) {
// try {
// if (remoteEndpointBasic != null) {
// remoteEndpointBasic.sendBinary(message, last);
// }
// } catch (IOException e) {
// // TODO Auto-generated catch block
// e.printStackTrace();
// }
// }
// }
