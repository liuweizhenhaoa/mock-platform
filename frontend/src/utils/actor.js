export const LOCAL_ACTOR = 'local'

/**
 * Single display rule for owner / createdBy / updatedBy / activity actors.
 * No-login mode stores `local`; authenticated mode stores the real login name.
 */
export function actorLabel(actor) {
  if (!actor) return '-'
  return actor === LOCAL_ACTOR ? '本机用户' : actor
}

export function isLocalActor(actor) {
  return actor === LOCAL_ACTOR
}
