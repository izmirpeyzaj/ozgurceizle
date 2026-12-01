import {api, episodeTitle, looksLikeHls, playableSources, subtitlesFor} from './api';
import type {EpisodeItem, MediaItem, StreamResult} from './api';
import {historyKey, recordProgress, resumePosition} from './history';
import {introFor} from './intro';
import {allLists, toggleInList} from './lists';
import {PLAYBACK_RATES, readStorage, writeStorage} from './player/playerUtils';
import {maxVideoHeight} from './quality';
import {addWatchTime} from './stats';

/** Native side of the Android build (MainActivity.PlayerBridge → PlayerActivity). */
interface PlayerBridge {
  play(payload: string): boolean;
}

/** Callbacks the native player calls back into the page (MainActivity companion). */
interface NativeHooks {
  __ozNativeRefresh?: (position: number, sourceIndex: number) => void;
  /** `autoCount`: automatic advances in a row without user input (0 when the user asked for it). */
  __ozNativeNext?: (autoCount?: number) => void;
  __ozNativeProgress?: (position: number, duration: number) => void;
  __ozNativeRate?: (rate: number) => void;
  __ozNativeToggleList?: (id: string) => void;
}

function bridge(): PlayerBridge | null {
  return (window as unknown as {OzgurceizlePlayer?: PlayerBridge}).OzgurceizlePlayer ?? null;
}

/** True on Android phones and TVs, where playback uses ExoPlayer instead of the web player. */
export function hasNativePlayer(): boolean {
  return bridge() !== null;
}

/** The episode after `episode` in season/episode order, if any. */
function episodeAfter(item: MediaItem, episode: EpisodeItem): EpisodeItem | null {
  const sorted = [...item.episodes].sort((a, b) => a.season - b.season || a.episode - b.episode);
  const at = sorted.findIndex(e => e.url === episode.url);
  return at >= 0 ? (sorted[at + 1] ?? null) : null;
}

/** "1. Sezon 3. Bölüm · Bölümün adı" (bilgi ekranı ve alt çubuk için). */
function episodeLine(ep: EpisodeItem): string {
  const numbered = [ep.season > 0 ? `${ep.season}. Sezon` : '', ep.episode > 0 ? `${ep.episode}. Bölüm` : '']
    .filter(Boolean)
    .join(' ');
  const name = ep.title.trim();
  return [numbered, name && !numbered.includes(name) ? name : ''].filter(Boolean).join(' · ');
}

/* ------------------------------------------------------ oynatma hızı */

type ContentType = 'movie' | 'series' | 'live';
/** Profil başına, içerik türüne göre son hız: {movie: 1.25, series: 1.5}. */
const RATE_KEY = 'ozgurceizle.playbackRate.v1';
/** Web oynatıcının (HlsPlayer) tek hız ayarı; native kayıt yoksa ondan başlanır. */
const WEB_RATE_KEY = 'ozgurceizle:playback-rate';

function validRate(value: unknown): number | undefined {
  return typeof value === 'number' && (PLAYBACK_RATES as readonly number[]).includes(value) ? value : undefined;
}

function savedRates(): Partial<Record<ContentType, number>> {
  return readStorage<Partial<Record<ContentType, number>>>(
    RATE_KEY,
    raw => {
      const parsed: unknown = JSON.parse(raw);
      return parsed && typeof parsed === 'object' ? (parsed as Partial<Record<ContentType, number>>) : undefined;
    },
    {},
  );
}

function savedRate(type: ContentType): number {
  if (type === 'live') return 1;
  return validRate(savedRates()[type]) ?? readStorage(WEB_RATE_KEY, raw => validRate(Number(raw)), 1);
}

function saveRate(type: ContentType, rate: number) {
  if (type === 'live' || validRate(rate) === undefined) return;
  writeStorage(RATE_KEY, JSON.stringify({...savedRates(), [type]: rate}));
}

/** Süresi dolan link yenilemesi; aynı içerikte en fazla bu kadar. */
const MAX_REFRESHES = 3;

/**
 * Opens the native player with every source of the title, starting at the
 * chosen one; the native side falls back to the next source on its own.
 */
export function playNatively(
  title: string,
  stream: StreamResult,
  startIndex = 0,
  startAt = 0,
  history?: {item: MediaItem | null; episode: EpisodeItem | null},
  refreshes = 0,
  autoAdvances = 0,
): boolean {
  const native = bridge();
  if (!native) return false;
  const hooks = window as unknown as NativeHooks;
  const refreshTarget = history?.item ? {item: history.item, episode: history.episode} : null;
  const canRefresh = Boolean(refreshTarget) && refreshes < MAX_REFRESHES;
  // Tüm kaynaklar uzun izlemeden sonra düşerse (imzalı link ~1 saatte dolar)
  // native oynatıcı kapanır ve buradan taze link istenir; aynı saniyeden devam.
  hooks.__ozNativeRefresh =
    canRefresh && refreshTarget
      ? (position, sourceIndex) => {
          void (async () => {
            try {
              const fresh = refreshTarget.episode
                ? await api.episodeStream(refreshTarget.item, refreshTarget.episode, true)
                : await api.movieStream(refreshTarget.item, true);
              if (!fresh || playableSources(fresh).length === 0) return;
              const oldLabel = playableSources(stream)[sourceIndex]?.label;
              const same = playableSources(fresh).findIndex(v => v.label === oldLabel);
              playNatively(title, fresh, same >= 0 ? same : 0, position, history, refreshes + 1, autoAdvances);
            } catch {
              /* yenilenemedi: kullanıcı listeden tekrar açabilir */
            }
          })();
        }
      : undefined;
  // Next episode: the native player shows a button (and starts it on its own
  // near the end of an episode); this resolves its stream and reopens the player.
  // The count of automatic advances travels along, so the new player can ask
  // "Hâlâ izliyor musun?" after a few of them.
  const next = history?.item && history.episode ? episodeAfter(history.item, history.episode) : null;
  const show = history?.item ?? null;
  hooks.__ozNativeNext =
    next && show
      ? autoCount => {
          void (async () => {
            try {
              const nextStream = await api.episodeStream(show, next);
              if (!nextStream || playableSources(nextStream).length === 0) return;
              playNatively(
                `${show.title} • ${episodeTitle(next)}`,
                nextStream,
                0,
                resumePosition(show, next),
                {item: show, episode: next},
                0,
                Math.max(0, Math.floor(Number(autoCount) || 0)),
              );
            } catch {
              /* açılamadı: kullanıcı dizi penceresinden seçebilir */
            }
          })();
        }
      : undefined;
  // The native player reports its position back (MainActivity.reportProgress);
  // it lands in the same watch history as the web player.
  const target = history?.item ? {item: history.item, episode: history.episode} : null;
  // Reports come every 5 s; the gap between two of them is time actually watched (a seek makes a jump that is skipped).
  let last = startAt;
  hooks.__ozNativeProgress = target
    ? (position, duration) => {
        recordProgress(target.item, target.episode, position, duration);
        const delta = position - last;
        last = position;
        if (delta > 0 && delta <= 15) addWatchTime(delta, target.episode ? 'series' : 'movie', target.item.title);
      }
    : undefined;
  const contentType: ContentType = target ? (target.episode ? 'series' : target.item.mediaType) : 'movie';
  hooks.__ozNativeRate = rate => saveRate(contentType, rate);
  // Lists: the series itself for an episode, the movie otherwise (same as the web player).
  const listTarget = target?.item ?? null;
  hooks.__ozNativeToggleList = listTarget ? id => toggleInList(id, listTarget) : undefined;
  const listKey = listTarget ? historyKey(listTarget) : null;
  const lists = listKey
    ? allLists().map(l => ({id: l.id, name: l.name, contains: l.entries.some(e => e.key === listKey)}))
    : [];

  const sources = playableSources(stream).map(s => ({
    label: s.label,
    url: s.streamUrl,
    isHls: looksLikeHls(s),
    subtitles: subtitlesFor(s, stream).map(t => ({
      url: t.file,
      label: t.label,
      language: t.language,
      default: t.default,
    })),
  }));
  if (sources.length === 0) return false;
  const item = target?.item ?? null;
  const episode = target?.episode ?? null;
  return native.play(
    JSON.stringify({
      title,
      heading: item?.title ?? title,
      subtitle: episode ? episodeLine(episode) : (item?.year ?? ''),
      description: item?.description ?? '',
      contentType,
      startIndex,
      startAt,
      sources,
      maxHeight: maxVideoHeight(),
      canRefresh,
      next: next ? episodeTitle(next) : null,
      speed: savedRate(contentType),
      intro: item && episode ? introFor(item.url) : null,
      lists,
      autoAdvances,
    }),
  );
}
