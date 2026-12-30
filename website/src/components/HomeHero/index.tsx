import React from 'react';
import Link from '@docusaurus/Link';
import Translate from '@docusaurus/Translate';
import HeroArchitectureFlow from '@site/src/components/HeroArchitectureFlow';

export default function HomeHero(): React.JSX.Element {
  return (
    <header className="home-hero">
      <div className="container">
        <div className="home-hero__grid">
          <div>
            <span className="home-hero__eyebrow">
              <Translate id="home.hero.eyebrow">
                开源分布式 IM · 单调定序 · 可靠送达 · 多端同步
              </Translate>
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
                CheeseIM 提供邮局域六服务架构、统一二进制 Protobuf 协议、Go 与 TypeScript SDK 以及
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

          <HeroArchitectureFlow />
        </div>
      </div>
    </header>
  );
}
