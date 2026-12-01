import { filterInteger, optionCodes, optionLabels, type SpecFilters } from './auctionQuery';

export type SpecFilterError = { field: keyof SpecFilters; message: string };

type Props = {
  draft: SpecFilters;
  applied: boolean;
  error: SpecFilterError | null;
  onChange: (draft: SpecFilters) => void;
  onApply: (filters: SpecFilters) => void;
  onError: (error: SpecFilterError) => void;
};

const enhancementFields = [
  ['minEnhancement', '최소 강화'],
  ['maxEnhancement', '최대 강화'],
] as const;

export function AuctionSpecFilters({ draft, applied, error, onChange, onApply, onError }: Props) {
  function submit() {
    const next = { ...draft };
    for (const [field] of enhancementFields) {
      next[field] = filterInteger(draft[field], 0, 15);
      if (draft[field] && !next[field]) {
        return onError({ field, message: '강화 단계는 0~15 사이의 정수로 입력해 주세요.' });
      }
    }
    if (next.minEnhancement && next.maxEnhancement && Number(next.minEnhancement) > Number(next.maxEnhancement)) {
      return onError({ field: 'maxEnhancement', message: '최대 강화는 최소 강화 이상이어야 합니다.' });
    }
    for (const code of optionCodes) {
      next[code] = filterInteger(draft[code], 1, 10_000);
      if (draft[code] && !next[code]) {
        return onError({ field: code, message: '옵션 최소값은 1~10,000 사이의 정수로 입력해 주세요.' });
      }
    }
    onApply(next);
  }

  function numberField(field: typeof enhancementFields[number][0] | keyof typeof optionLabels, label: string) {
    const invalid = error?.field === field;
    return (
      <label className="market-spec-field" key={field}>
        {label}
        <input type="text" inputMode="numeric" value={draft[field]}
          disabled={draft.hasOptions === 'false' && Object.hasOwn(optionLabels, field)}
          aria-invalid={invalid || undefined}
          aria-describedby={invalid ? 'market-spec-error' : field === 'CRITICAL_RATE' ? 'market-spec-basis-points' : undefined}
          onChange={event => onChange({ ...draft, [field]: event.target.value })} />
      </label>
    );
  }

  return (
    <details className="market-spec-filters" open={applied || undefined}>
      <summary>강화·옵션 필터{applied && <span className="market-spec-applied">적용 중</span>}</summary>
      <form aria-label="강화·옵션 검색" onSubmit={event => {
        event.preventDefault();
        submit();
      }}>
        <div className="market-spec-grid">
          {enhancementFields.map(([field, label]) => numberField(field, label))}
          <label className="market-spec-field">
            옵션 유무
            <select value={draft.hasOptions} onChange={event => {
              const choice = event.target.value as SpecFilters['hasOptions'];
              // 옵션 없음 조건은 개별 옵션의 최소값과 함께 적용할 수 없다.
              onChange(choice === 'false'
                ? { ...draft, hasOptions: choice, ATTACK_POWER: '', CRITICAL_RATE: '' }
                : { ...draft, hasOptions: choice });
            }}>
              <option value="">전체</option>
              <option value="true">옵션 있음</option>
              <option value="false">옵션 없음</option>
            </select>
          </label>
          {optionCodes.map(code => numberField(code, optionLabels[code]))}
        </div>
        <div className="market-spec-actions">
          <small id="market-spec-basis-points">치명타 확률 100bp = 1%</small>
          <button className="market-primary" type="submit">필터 적용</button>
        </div>
        {error && <p id="market-spec-error" role="alert">{error.message}</p>}
      </form>
    </details>
  );
}
