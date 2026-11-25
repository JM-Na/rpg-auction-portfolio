export function retryAfterSeconds(response: Response) {
  const seconds = Number(response.headers.get('Retry-After'));
  return Number.isSafeInteger(seconds) && seconds > 0 ? seconds : 0;
}
