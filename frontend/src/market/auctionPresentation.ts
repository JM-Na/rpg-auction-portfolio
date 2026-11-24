export const goldFormat = new Intl.NumberFormat('ko-KR');
export const timeFormat = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'medium', timeStyle: 'short' });

export function remainingTime(milliseconds: number) {
  const minutes = Math.ceil(milliseconds / 60_000);
  if (minutes <= 0) return '마감 시각 경과';
  const hours = Math.floor(minutes / 60);
  return hours > 0 ? `${hours}시간 ${minutes % 60}분 남음` : `${minutes}분 남음`;
}
