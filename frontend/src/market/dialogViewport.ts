// 모바일 키보드가 레이아웃 높이를 유지하더라도 실제 보이는 영역 안에 모달을 배치한다.
export function trackDialogViewport(dialog: HTMLDialogElement) {
  const viewport = window.visualViewport;
  if (!viewport) return;

  const position = () => {
    dialog.style.setProperty('--dialog-viewport-height', `${viewport.height}px`);
    dialog.style.setProperty('--dialog-viewport-center', `${viewport.offsetTop + viewport.height / 2}px`);
  };

  position();
  viewport.addEventListener('resize', position);
  viewport.addEventListener('scroll', position);
  return () => {
    viewport.removeEventListener('resize', position);
    viewport.removeEventListener('scroll', position);
  };
}
