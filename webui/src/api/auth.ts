/** 认证模块 API。对应后端 /auth/*。 */
import http, { unwrap } from '@/utils/http';
import type {
  AdminPermissions,
  AdminUser,
  ChangePasswordRequest,
  LegalAgreement,
  LegalAgreementKind,
  LegalAgreementRef,
  LoginRequest,
  LoginResponse,
  RegisterRequest,
  RegistrationSettings,
  SendVerifyCodeRequest,
  SendVerifyCodeResult,
  SmtpVerifyResult,
  ApiResponse,
} from '@/types/api';

export const authApi = {
  login(payload: LoginRequest) {
    return unwrap<LoginResponse>(http.post<ApiResponse<LoginResponse>>('/auth/login', payload));
  },
  logout(token?: string) {
    return unwrap<void>(
      http.post<ApiResponse<void>>('/auth/logout', null, {
        headers: token ? { Authorization: `Bearer ${token}` } : undefined,
        timeout: 5_000,
      }),
    );
  },
  me() {
    return unwrap<AdminUser>(http.get<ApiResponse<AdminUser>>('/auth/me'));
  },
  permissions() {
    return unwrap<AdminPermissions>(
      http.get<ApiResponse<AdminPermissions>>('/auth/permissions', { timeout: 5_000 }),
    );
  },
  /** The deployment or plugin agreement in the given language. */
  legalAgreement(kind: LegalAgreementKind, locale: string) {
    return unwrap<LegalAgreement>(
      http.get<ApiResponse<LegalAgreement>>(`/auth/legal-agreements/${kind}`, {
        params: { locale },
        timeout: 10_000,
      }),
    );
  },
  /** Root agrees, once per deployment, to the deployment agreement it was shown (quoting its version and digest). */
  acceptLegalConsent(agreement: LegalAgreementRef) {
    return unwrap<AdminPermissions>(
      http.post<ApiResponse<AdminPermissions>>(
        '/auth/legal-consent',
        { version: agreement.version, locale: agreement.locale, sha256: agreement.sha256 },
        { timeout: 10_000 },
      ),
    );
  },
  register(payload: RegisterRequest) {
    return unwrap<LoginResponse>(http.post<ApiResponse<LoginResponse>>('/auth/register', payload));
  },
  sendVerifyCode(payload: SendVerifyCodeRequest) {
    return unwrap<SendVerifyCodeResult>(
      http.post<ApiResponse<SendVerifyCodeResult>>('/auth/send-verify-code', payload),
    );
  },
  registrationSettings() {
    return unwrap<RegistrationSettings>(
      http.get<ApiResponse<RegistrationSettings>>('/auth/registration-settings'),
    );
  },
  changePassword(payload: ChangePasswordRequest) {
    return unwrap<void>(http.post<ApiResponse<void>>('/auth/password', payload));
  },
  verifySmtp(token: string) {
    return unwrap<SmtpVerifyResult>(
      http.post<ApiResponse<SmtpVerifyResult>>('/auth/smtp-verify', { token }),
    );
  },
};
