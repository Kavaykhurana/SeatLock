import {defineConfig} from "vite"
const target=process.env.API_TARGET||"http://127.0.0.1:28080"
export default defineConfig({server:{proxy:{"/api":target,"/oauth2":target,"/login":target}}})
