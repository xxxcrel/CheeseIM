import React from 'react';
import Link from '@docusaurus/Link';
import Translate from '@docusaurus/Translate';

export default function HomeHero(): React.JSX.Element {
  return (
    <header className="home-hero">
      <div className="container">
        <div className="home-hero__grid">
          <div>
            <span className="home-hero__eyebrow">
              Java 25 · Netty · Dubbo 3 · Kafka · PostgreSQL · Go 1.26 · React 19
            </span>
            <h1 className="home-hero__title">
              <Translate id="home.hero.title">构建你的专属即时通讯平台</Translate>
            </h1>
            <p className="home-hero__subtitle">
              <Translate id="home.hero.subtitle">
                模块化、可扩展、面向开发者的开源即时通讯基础设施。
              </Translate>
            </p>
            <p className="home-hero__desc">
              <Translate id="home.hero.desc">
                CheeseIM 提供邮局域六服务架构、统一二进制 Protobuf 协议、Go Client SDK 以及
                Web / 桌面 / 终端三端参考应用，帮助开发者快速理解、接入并扩展生产级 IM 系统。
              </Translate>
            </p>
            <div className="home-hero__actions">
              <Link className="home-btn home-btn--primary" to="/docs/getting-started/quick-start">
                <Translate id="home.hero.cta.start">快速开始</Translate>
              </Link>
              <Link className="home-btn home-btn--secondary" to="/docs/concepts/overall-architecture">
                <Translate id="home.hero.cta.arch">探索架构全景</Translate>
              </Link>
              <Link className="home-btn home-btn--ghost" href="https://github.com/xxxcrel/CheeseIM">
                <Translate id="home.hero.cta.github">查看 GitHub</Translate>
              </Link>
            </div>
          </div>

          <div className="home-hero__visual" aria-label="CheeseIM Pipeline">
            <div className="home-hero__visual-header">
              <span>
                <Translate id="home.hero.pipeline.wire">message_protocol.proto · 二进制帧</Translate>
              </span>
              <span>TCP :5148 / WS :5147</span>
            </div>
            <div className="home-hero__pipeline">
              <div className="home-hero__node">
                <div>
                  <strong>postoffice</strong>
                  <div>
                    <span>
                      <Translate id="home.hero.pipeline.postoffice">
                        长连接接入 · HS256 鉴权 · 路由维护
                      </Translate>
                    </span>
                  </div>
                </div>
                <span className="home-hero__node-tag">INGRESS</span>
              </div>
              <div className="home-hero__node">
                <div>
                  <strong>postmaster</strong>
                  <div>
                    <span>
                      <Translate id="home.hero.pipeline.postmaster">
                        分段 seq · 五段批处理 · 历史落库与群扩散
                      </Translate>
                    </span>
                  </div>
                </div>
                <span className="home-hero__node-tag">HISTORY / DELIVERY</span>
              </div>
              <div className="home-hero__node">
                <div>
                  <strong>postman</strong>
                  <div>
                    <span>
                      <Translate id="home.hero.pipeline.postman">
                        内网 :5149 合帧直推 · AIMD 熔断 · 控制事件补偿
                      </Translate>
                    </span>
                  </div>
                </div>
                <span className="home-hero__node-tag">DIRECT PUSH</span>
              </div>
              <div className="home-hero__node">
                <div>
                  <strong>postbox</strong>
                  <div>
                    <span>
                      <Translate id="home.hero.pipeline.postbox">
                        零 DB 离线推送 · 厂商舱壁 · APNs / FCM / OEM
                      </Translate>
                    </span>
                  </div>
                </div>
                <span className="home-hero__node-tag">OFFLINE_PUSH</span>
              </div>
              <div className="home-hero__node">
                <div>
                  <strong>api-server + business</strong>
                  <div>
                    <span>
                      <Translate id="home.hero.pipeline.control">
                        HTTP 控制面 :18079 · 会话/好友/群/增量同步
                      </Translate>
                    </span>
                  </div>
                </div>
                <span className="home-hero__node-tag">CONTROL PLANE</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </header>
  );
}
