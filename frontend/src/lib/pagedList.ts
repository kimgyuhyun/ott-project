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
export async function fetchUnseenItems<T>(
  loaded: T[],
  pageSize: number,
  getId: (item: T) => number | string,
  fetchPage: (page: number) => Promise<{ items: T[]; hasMore: boolean }>,
): Promise<{ items: T[]; hasMore: boolean }> {
  const ids = new Set(loaded.map(getId));
  for (let page = Math.floor(loaded.length / pageSize); ; page++) {
    const data = await fetchPage(page);
    const items = data.items.filter((item) => !ids.has(getId(item)));
    if (items.length > 0 || !data.hasMore)
      return { items, hasMore: data.hasMore };
  }
}

/** 전체 개수를 주는 목록(PagedResponse)의 다음 쪽 */
export function fetchMoreItems<T extends { id: number }>(
  loaded: T[],
  fetchPage: (page: number) => Promise<PagedResponse<T>>,
) {
  return fetchUnseenItems(
    loaded,
    LIST_PAGE_SIZE,
    (item) => item.id,
    async (page) => {
      const data = await fetchPage(page);
      return {
        items: data.items,
        hasMore: (page + 1) * LIST_PAGE_SIZE < data.total,
      };
    },
  );
}
