import type { SignupFields } from './authApi';

type SignupInput = keyof SignupFields | 'confirmation';
export type SignupErrors = Partial<Record<SignupInput, string>>;

const asciiEdgeWhitespace = /^[\t-\r ]+|[\t-\r ]+$/g;
// Java String.strip() uses Character.isWhitespace, which leaves nonbreaking spaces intact.
const javaWhitespace = '[\\t-\\r\\u001c-\\u0020\\u1680\\u2000-\\u2006\\u2008-\\u200a\\u2028\\u2029\\u205f\\u3000]';
const displayEdgeWhitespace = new RegExp(`^${javaWhitespace}+|${javaWhitespace}+$`, 'gu');
const unpairedSurrogate = /\p{Surrogate}/u;

export const signupHints = {
  loginId: '영문·숫자·밑줄 4~32자',
  password: '15~128자',
  displayName: '1~40자',
};

function lengthInRange(value: string, minimum: number, maximum: number) {
  const length = Array.from(value).length;
  return length >= minimum && length <= maximum;
}

export function signupFieldMessage(field: keyof SignupFields, code?: string) {
  if (code === 'OUT_OF_RANGE') return `${signupHints[field]}로 입력해 주세요.`;
  if (code === 'INVALID_FORMAT') {
    if (field === 'loginId') return '영문·숫자·밑줄만 입력할 수 있습니다.';
    return '사용할 수 없는 문자가 포함되어 있습니다.';
  }
  return '입력값을 확인해 주세요.';
}

export function validateSignup({ loginId, password, displayName }: SignupFields, confirmation: string) {
  const errors: SignupErrors = {};
  const id = loginId.replace(asciiEdgeWhitespace, '');
  const name = displayName.replace(displayEdgeWhitespace, '');

  if (/[^A-Za-z0-9_]/.test(id)) errors.loginId = signupFieldMessage('loginId', 'INVALID_FORMAT');
  else if (!lengthInRange(id, 4, 32)) errors.loginId = signupFieldMessage('loginId', 'OUT_OF_RANGE');

  if (unpairedSurrogate.test(password)) errors.password = signupFieldMessage('password', 'INVALID_FORMAT');
  else if (!lengthInRange(password, 15, 128)) errors.password = signupFieldMessage('password', 'OUT_OF_RANGE');
  if (confirmation !== password) errors.confirmation = '입력한 비밀번호와 일치하지 않습니다.';

  if (unpairedSurrogate.test(name) || /\p{Cc}/u.test(name)) {
    errors.displayName = signupFieldMessage('displayName', 'INVALID_FORMAT');
  } else if (!lengthInRange(name, 1, 40)) {
    errors.displayName = signupFieldMessage('displayName', 'OUT_OF_RANGE');
  }
  return errors;
}
