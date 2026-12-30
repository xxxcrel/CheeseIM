import React from 'react';
import Link from '@docusaurus/Link';
import useBaseUrl from '@docusaurus/useBaseUrl';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
import Translate, { translate } from '@docusaurus/Translate';

const SERVICES = [
  {
    name: 'postdesk',
    descId: 'home.arch.service.postdesk',
    desc: '前台柜台：HTTP 控制面入口、无状态 HS256 验签、两级限流与 /api/server/** S2S 管理面',
    to: '/docs/server/postdesk',
  },
  {
    name: 'postbook',
    descId: 'home.arch.service.postbook',
    desc: '名录账簿：用户、好友、黑名单、群组、会话增量同步与成员权限校验',
    to: '/docs/server/postbook',
  },
  {
    name: 'postdepot',
    descId: 'home.arch.service.postdepot',
    desc: '包裹仓：S3 / Local 对象存储封装、预签名直传直下、会话访问鉴权与缩略图加工',
    to: '/docs/server/postdepot',
  },
  {
    name: 'postoffice',
    descId: 'home.arch.service.postoffice',
    desc: '邮局大厅：Netty TCP/WS 网关、独立 authExecutor 三池隔离与 600s 在线路由维护',
    to: '/docs/server/postoffice',
  },
  {
    name: 'postmaster',
    descId: 'home.arch.service.postmaster',
    desc: '邮局局长：事务定序与历史提交、群扇出、在线直推与离线推送分流',
    to: '/docs/server/postmaster',
  },
  {
    name: 'postman',
    descId: 'home.arch.service.postman',
    desc: '信箱：零 DB 离线推送服务、纯 Redis 租约状态机与 APNs / FCM / OEM 厂商路由',
    to: '/docs/server/postman',
  },
];

export default function ArchitectureOverview(): React.JSX.Element {
  const { i18n } = useDocusaurusContext();
  const diagramPath =
    i18n.currentLocale === 'en'
      ? '/diagrams/cheeseim-architecture.en.svg'
      : '/diagrams/cheeseim-architecture.svg';
  const diagramUrl = useBaseUrl(diagramPath);

  return (
    <section className="home-section home-section--alt">
      <div className="container">
        <div className="home-section__header">
          <h2 className="home-section__title">
            <Translate id="home.arch.heading">邮局域六服务架构</Translate>
          </h2>
          <p className="home-section__subtitle">
            <Translate id="home.arch.subheading">
              postoffice 接入长连接，postmaster 将消息与序号一起提交到 PostgreSQL，再按 Redis 路由直推网关。离线推送由 postman 接手。
            </Translate>
          </p>
        </div>

        <div className="home-arch-frame">
          <img
            src={diagramUrl}
            alt={translate({
              id: 'home.arch.diagramAlt',
              message: 'CheeseIM 分布式服务架构总览',
            })}
            loading="lazy"
          />
          <div className="home-arch-services">
            {SERVICES.map((svc) => (
              <Link key={svc.name} className="home-service-pill" to={svc.to}>
                <div className="home-service-pill__name">{svc.name}</div>
                <div className="home-service-pill__desc">
                  {translate({ id: svc.descId, message: svc.desc })}
                </div>
              </Link>
            ))}
          </div>
        </div>
      </div>
    </section>
  );
}
