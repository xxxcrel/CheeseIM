import React from 'react';
import Link from '@docusaurus/Link';
import useBaseUrl from '@docusaurus/useBaseUrl';

const SERVICES = [
  {
    name: 'api-server',
    desc: 'HTTP 入口 (:18079)、无状态 HS256 验签、两级限流与 /api/server/** S2S 管理面',
    to: '/docs/server/api-server',
  },
  {
    name: 'business',
    desc: '用户、好友、黑名单、群组、会话增量同步与零缓存实时权限校验',
    to: '/docs/server/business',
  },
  {
    name: 'postoffice',
    desc: 'Netty TCP/WS 网关、独立 authExecutor 三池隔离与 600s 在线路由维护',
    to: '/docs/server/postoffice',
  },
  {
    name: 'postmaster',
    desc: '分段 seq 分配、INGRESS 批处理、HISTORY 微批落库与群聊分级扩散',
    to: '/docs/server/postmaster',
  },
  {
    name: 'postman',
    desc: '内网 :5149 多通道合帧直推、AIMD 熔断、控制事件补偿与离线事件投递',
    to: '/docs/server/postman',
  },
  {
    name: 'postbox',
    desc: '零 DB 离线推送服务、纯 Redis 租约状态机与 APNs / FCM / OEM 厂商路由',
    to: '/docs/server/postbox',
  },
];

export default function ArchitectureOverview(): React.JSX.Element {
  const diagramUrl = useBaseUrl('/diagrams/cheeseim-architecture.svg');
  return (
    <section className="home-section home-section--alt">
      <div className="container">
        <div className="home-section__header">
          <h2 className="home-section__title">邮局域六服务架构</h2>
          <p className="home-section__subtitle">
            接入、定序落库、在线直推、离线推送与控制面各司其职；以 PostgreSQL 为主存储并通过 SPI 扩展 MySQL / MongoDB。
          </p>
        </div>

        <div className="home-arch-frame">
          <img src={diagramUrl} alt="CheeseIM 分布式服务架构总览" loading="lazy" />
          <div className="home-arch-services">
            {SERVICES.map((svc) => (
              <Link key={svc.name} className="home-service-pill" to={svc.to}>
                <div className="home-service-pill__name">{svc.name}</div>
                <div className="home-service-pill__desc">{svc.desc}</div>
              </Link>
            ))}
          </div>
        </div>
      </div>
    </section>
  );
}
