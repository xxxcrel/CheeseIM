package types

// UserProfile 表示用户公开基础资料（昵称与头像）。
type UserProfile struct {
	UserID    string `json:"userId"`
	Nickname  string `json:"nickname"`
	AvatarURL string `json:"avatarUrl"`
}

// UpdateUserProfileInput 表示当前用户自助资料更新参数（nil 表示不修改）。
type UpdateUserProfileInput struct {
	Nickname  *string `json:"nickname,omitempty"`
	AvatarURL *string `json:"avatarUrl,omitempty"`
}

// OnlineDevice 表示当前账号在一个在线终端上的连接快照。
type OnlineDevice struct {
	DeviceID       string `json:"deviceId"`
	SessionID      string `json:"sessionId"`
	PlatformID     int    `json:"platformId"`
	PlatformName   string `json:"platformName"`
	GatewayNode    string `json:"gatewayNode"`
	ConnectedAt    int64  `json:"connectedAt"`
	LastActiveTime int64  `json:"lastActiveTime"`
	Current        bool   `json:"current"`
}

// GroupDetail 表示群组详细资料与当前用户在群内的角色与禁言状态。
type GroupDetail struct {
	GroupID                string `json:"groupId"`
	GroupName              string `json:"groupName"`
	AvatarURL              string `json:"avatarUrl"`
	Notification           string `json:"notification"`
	Introduction           string `json:"introduction"`
	CreatorUserID          string `json:"creatorUserId"`
	OwnerUserID            string `json:"ownerUserId"`
	Status                 int    `json:"status"`
	GroupType              int    `json:"groupType"`
	MemberCount            int64  `json:"memberCount"`
	MyRoleLevel            int    `json:"myRoleLevel"`
	MyMuteEndTime          int64  `json:"myMuteEndTime"`
	NotificationUpdateTime int64  `json:"notificationUpdateTime"`
	NotificationUserID     string `json:"notificationUserId"`
	CreateTime             int64  `json:"createTime"`
}

// GroupMember 表示群成员详情（聚合用户头像、群昵称、角色与禁言截止时间）。
type GroupMember struct {
	GroupID       string `json:"groupId"`
	UserID        string `json:"userId"`
	DisplayName   string `json:"displayName"`
	GroupNickname string `json:"groupNickname"`
	UserNickname  string `json:"userNickname"`
	AvatarURL     string `json:"avatarUrl"`
	RoleLevel     int    `json:"roleLevel"`
	MuteEndTime   int64  `json:"muteEndTime"`
	JoinTime      int64  `json:"joinTime"`
}

// GroupInfoUpdateInput 表示群资料更新参数（nil 字段不修改）。
type GroupInfoUpdateInput struct {
	GroupName    *string `json:"groupName,omitempty"`
	Notification *string `json:"notification,omitempty"`
	Introduction *string `json:"introduction,omitempty"`
	AvatarURL    *string `json:"avatarUrl,omitempty"`
}
