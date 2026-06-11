import axios from 'axios'

const api = axios.create({
  baseURL: '/api',
  timeout: 120000
})

export function triggerScan() {
  return api.post('/scan')
}

export function uploadScan(file) {
  const formData = new FormData()
  formData.append('file', file)
  return api.post('/scan/upload', formData, {
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}

export function checkHealth() {
  return api.get('/health')
}
