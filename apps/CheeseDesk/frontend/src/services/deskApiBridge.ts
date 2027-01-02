import { Call } from "@wailsio/runtime";
import type {
  GroupDetailRecord,
  GroupMemberRecord,
  OnlineDeviceRecord,
} from "@cheeseim/ui";

const ROSTER_SERVICE_PREFIX = "github.com/cheeseim/cheesedesk/internal/service.RosterService";
const SETTINGS_SERVICE_PREFIX = "github.com/cheeseim/cheesedesk/internal/service.SettingsService";
const AGENT_SERVICE_PREFIX = "github.com/cheeseim/cheesedesk/internal/service.AgentService";

export interface DeskAgentRuntimeInfo {
  hostKind: string;
  addr: string;
  authToken: string;
  wsUrl: string;
  running: boolean;
}

export interface DeskUserProfile {
  userId: string;
  nickname: string;
  avatarUrl: string;
}

export interface DeskAppIconPreset {
  id: string;
  name: string;
  nameEn: string;
  group: "classic" | "style" | string;
  description: string;
  descriptionEn: string;
}

/** 设置预览和 favicon 共用版本化地址，切换资源时绕过 WebView 的旧图缓存。 */
export function deskAppIconUrl(id: string): string {
  return `/app-icons/${encodeURIComponent(id)}.png?v=2`;
}

/**
 * CheeseDesk 群管理、个人资料头像与在线设备 Wails 运行时桥接层。
 */
export async function deskGetGroupDetail(groupId: string): Promise<GroupDetailRecord> {
  return (await Call.ByName(`${ROSTER_SERVICE_PREFIX}.GetGroupDetail`, groupId)) as GroupDetailRecord;
}

export async function deskListGroupMembers(groupId: string): Promise<GroupMemberRecord[]> {
  const res = await Call.ByName(`${ROSTER_SERVICE_PREFIX}.ListGroupMembers`, groupId);
  return Array.isArray(res) ? (res as GroupMemberRecord[]) : [];
}

export async function deskUpdateGroupInfo(
  groupId: string,
  patch: { groupName?: string; notification?: string; introduction?: string; avatarUrl?: string },
): Promise<GroupDetailRecord> {
  return (await Call.ByName(
    `${ROSTER_SERVICE_PREFIX}.UpdateGroupInfo`,
    groupId,
    patch,
  )) as GroupDetailRecord;
}

export async function deskLeaveGroup(groupId: string): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.LeaveGroup`, groupId);
}

export async function deskSetGroupMemberRole(
  groupId: string,
  userId: string,
  roleLevel: number,
): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.SetGroupMemberRole`, groupId, userId, roleLevel);
}

export async function deskMuteGroupMember(
  groupId: string,
  userId: string,
  muteSeconds: number,
): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.MuteGroupMember`, groupId, userId, muteSeconds);
}

export async function deskTransferGroupOwner(
  groupId: string,
  newOwnerUserId: string,
): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.TransferGroupOwner`, groupId, newOwnerUserId);
}

export async function deskUpdateMyGroupNickname(groupId: string, nickname: string): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.UpdateMyGroupNickname`, groupId, nickname);
}

export async function deskRenameGroupBot(
  groupId: string,
  botUserId: string,
  displayName: string,
): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.RenameGroupBot`, groupId, botUserId, displayName);
}

export async function deskDeleteGroupBot(
  groupId: string,
  botUserId: string,
): Promise<void> {
  await Call.ByName(`${ROSTER_SERVICE_PREFIX}.DeleteGroupBot`, groupId, botUserId);
}

export async function deskGetMyProfile(): Promise<DeskUserProfile> {
  return (await Call.ByName(`${SETTINGS_SERVICE_PREFIX}.GetMyProfile`)) as DeskUserProfile;
}

export async function deskUpdateProfile(patch: {
  nickname?: string;
  avatarUrl?: string;
}): Promise<DeskUserProfile> {
  return (await Call.ByName(`${SETTINGS_SERVICE_PREFIX}.UpdateProfile`, patch)) as DeskUserProfile;
}

export async function deskUploadAvatarBytes(
  fileName: string,
  mimeType: string,
  dataBase64: string,
): Promise<string> {
  const url = await Call.ByName(
    `${SETTINGS_SERVICE_PREFIX}.UploadAvatarBytes`,
    fileName,
    mimeType,
    dataBase64,
  );
  if (typeof url !== "string" || !url.trim()) {
    throw new Error("头像上传未返回地址");
  }
  return url.trim();
}

export async function deskListOnlineDevices(): Promise<OnlineDeviceRecord[]> {
  const res = await Call.ByName(`${SETTINGS_SERVICE_PREFIX}.ListOnlineDevices`);
  return Array.isArray(res) ? (res as OnlineDeviceRecord[]) : [];
}

export async function deskListAppIcons(): Promise<DeskAppIconPreset[]> {
  const res = await Call.ByName(`${SETTINGS_SERVICE_PREFIX}.ListAppIcons`);
  return Array.isArray(res) ? (res as DeskAppIconPreset[]) : [];
}

export async function deskGetAgentRuntimeInfo(): Promise<DeskAgentRuntimeInfo> {
  return (await Call.ByName(`${AGENT_SERVICE_PREFIX}.GetRuntimeInfo`)) as DeskAgentRuntimeInfo;
}
