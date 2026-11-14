// One active request at a time. A late finisher must never clear a newer request.
export function createRequestTracker({ onChange = () => {} } = {}) {
  let activeRequest = null

  return {
    get activeRequest() { return activeRequest },

    begin(requestId, controller, metadata = {}) {
      const request = { requestId, controller, ...metadata }
      activeRequest = request
      onChange(true)
      return request
    },

    isCurrent(request) { return activeRequest === request },

    finish(request) {
      if (activeRequest !== request) return false
      activeRequest = null
      onChange(false)
      return true
    },

    cancelActive() {
      const request = activeRequest
      activeRequest = null
      onChange(false)
      if (!request) return null
      request.controller.abort()
      return request
    }
  }
}
