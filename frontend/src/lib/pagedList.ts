import type { PagedResponse } from "@/types/common";

export const LIST_PAGE_SIZE = 10;

/** 새로 읽은 첫 쪽을 앞에 놓고, 이미 펼쳐 둔 나머지는 그대로 둔다. */
export function mergeFirstPage<T extends { id: number }>(
  firstPage: T[],
  loaded: T[],
): T[] {
  const ids = new Set(firstPage.map((item) => item.id));
  return [...firstPage, ...loaded.filter((item) => !ids.has(item.id))];
}

/**
 * 받은 개수 다음 쪽을 읽어 아직 없는 항목만 돌려준다.
 * 그사이 글이 늘거나 지워지면 쪽의 경계가 밀리므로, 모두 이미 받은 쪽이면 그다음 쪽까지 읽는다.
 */
export async function fetchMoreItems<T extends { id: number }>(
  loaded: T[],
  fetchPage: (page: number) => Promise<PagedResponse<T>>,
): Promise<{ items: T[]; hasMore: boolean }> {
  const ids = new Set(loaded.map((item) => item.id));
  for (let page = Math.floor(loaded.length / LIST_PAGE_SIZE); ; page++) {
    const data = await fetchPage(page);
    const items = data.items.filter((item) => !ids.has(item.id));
    const hasMore = (page + 1) * LIST_PAGE_SIZE < data.total;
    if (items.length > 0 || !hasMore) return { items, hasMore };
  }
}
