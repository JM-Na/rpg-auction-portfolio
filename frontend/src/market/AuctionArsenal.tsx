import dawnpathSword from '../assets/arsenal/dawnpath-sword.svg';
import guildCrest from '../assets/arsenal/guild-crest.svg';
import './auction-arsenal.css';

export function AuctionHeading({ title }: { title: string }) {
  return (
    <header className="market-heading">
      <div className="market-heading-content">
        <img className="arsenal-crest" src={guildCrest} alt="" width={52} height={59} />
        <div>
          <span className="market-brand">성채 병기고</span>
          <h1>{title}</h1>
        </div>
      </div>
    </header>
  );
}

export function AuctionItemArt({ itemName, large = false }: { itemName: string; large?: boolean }) {
  // 공개 경매 API에서 제공하는 아이템 이름으로 등록된 삽화를 찾는다.
  const art = itemName === '새벽길 연습검' ? dawnpathSword : null;
  return (
    <div className={large ? 'arsenal-art arsenal-art-large' : 'arsenal-art'} aria-hidden="true">
      <img className={art ? undefined : 'arsenal-placeholder'} src={art ?? guildCrest} alt="" />
    </div>
  );
}
