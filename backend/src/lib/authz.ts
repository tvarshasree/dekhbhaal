import { ApiError } from './errors';

export type UserRole = 'SHED_OWNER' | 'CARETAKER';
export type DeviceRole = 'SHED_DEVICE' | 'CARETAKER';

export interface AuthContext {
  deviceId: string;
  userId: string;
  userRole: UserRole;
  deviceRole: DeviceRole;
  shedId: string;
  tokenMatchType: 'CURRENT' | 'PREVIOUS';
  matchedTokenHash: string;
}

export function requireShedMember(auth: AuthContext, shedId: string): void {
  if (auth.shedId !== shedId) {
    throw new ApiError(403, 'NOT_A_MEMBER', 'Device does not belong to this shed.');
  }
}

export function requireShedOwner(auth: AuthContext, shedId: string, shedOwnerUserId: string): void {
  requireShedMember(auth, shedId);
  if (auth.userRole !== 'SHED_OWNER' || auth.userId !== shedOwnerUserId) {
    throw new ApiError(403, 'FORBIDDEN_ROLE', 'Only the shed owner can perform this action.');
  }
}

export function requireShedDevice(auth: AuthContext, shedId: string, activeShedDeviceId?: string): void {
  requireShedMember(auth, shedId);
  if (auth.deviceRole !== 'SHED_DEVICE' || !activeShedDeviceId || activeShedDeviceId !== auth.deviceId) {
    throw new ApiError(403, 'FORBIDDEN_ROLE', 'Only the registered active shed device can upload shed events.');
  }
}
