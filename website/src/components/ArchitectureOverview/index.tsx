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
    desc: '名录账簿：用户、好友、黑名单、群组、会话增量同步与零缓存实时权限校验',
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
    desc: '邮局局长：分段 seq 分配、INGRESS 批处理、HISTORY 微批落库与群聊分级扩散',
    to: '/docs/server/postmaster',
  },
  {
    name: 'postman',
    descId: 'home.arch.service.postman',
    desc: '邮递员：内网多通道合帧直推、AIMD 熔断、控制事件补偿与离线事件投递',
    to: '/docs/server/postman',
  },
  {
    name: 'postbox',
    descId: 'home.arch.service.postbox',
    desc: '信箱：零 DB 离线推送服务、纯 Redis 租约状态机与 APNs / FCM / OEM 厂商路由',
    to: '/docs/server/postbox',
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
            <Translate id="home.arch.heading">邮局域七服务架构</Translate>
          </h2>
          <p className="home-section__subtitle">
            <Translate id="home.arch.subheading">
              前台柜台、名录账簿、包裹仓、接入大厅、定序落库、在线直推与离线信箱各司其职；以 PostgreSQL 为主存储并通过 SPI 扩展 MySQL / MongoDB 与对象存储。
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
